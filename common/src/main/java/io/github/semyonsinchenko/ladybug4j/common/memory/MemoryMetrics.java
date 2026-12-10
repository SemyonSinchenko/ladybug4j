package io.github.semyonsinchenko.ladybug4j.common.memory;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * Thread-safe native-memory instrumentation. Byte gauges use exact atomics so limit decisions stay
 * correct under contention; event counters use low-contention adders whose sums are exact once
 * workers are joined. The high-water mark is diagnostic only (see {@link #highWaterBytes()}).
 *
 * <p>Copied bytes are attributable only through {@link #recordCopy(CopyReason, long)}: there is no
 * unattributed copy recording. {@code INTEROP} copies must stay zero across Arrow/FFM/Vector API
 * boundaries, except the one counted packing of one-byte Booleans into Arrow bits when a result is
 * exported; any other value fails the zero-copy acceptance tests.
 *
 * <p>Lifetime: one instance is shared for one execution and read after bounded joins ({@code
 * EXECUTION_GLOBAL}).
 */
public final class MemoryMetrics {

  /**
   * One recorded selection conversion. The source and target are the stable named selection forms
   * of the conversion; this layer never depends on the vector layer's enum type.
   */
  public record SelectionConversion(
      Enum<?> sourceForm, Enum<?> targetForm, long selectedCount, long metadataBytes) {}

  /** An immutable point-in-time view of every counter and gauge. */
  public record Snapshot(
      long currentBytes,
      long reservedBytes,
      long creditBytes,
      long highWaterBytes,
      long ownersAllocated,
      long ownersReleased,
      long ownersOutstanding,
      long leasesRetained,
      long leasesReleased,
      long leasesOutstanding,
      long resizes,
      long segmentViews,
      long arenasCreated,
      long arenasClosed,
      long arenasOutstanding,
      long arrowWrappers,
      long pagePins,
      long pageUnpins,
      long poolAllocations,
      long poolReuses,
      long poolDiscards,
      long selectionConversions,
      long selectionConversionMetadataBytes,
      long compactions,
      long compactedRows,
      long compactedBytes,
      long decodedCopyBytes,
      long interopCopyBytes,
      long spillCopyBytes,
      long growCopyBytes,
      long resultCopyBytes,
      long decimalWideningCopyBytes,
      long intervalNanosCopyBytes,
      long uuidBytesCopyBytes,
      long totalCopiedBytes) {}

  private final AtomicLong currentBytes = new AtomicLong();
  private final AtomicLong reservedBytes = new AtomicLong();
  private final AtomicLong creditBytes = new AtomicLong();
  private final AtomicLong highWaterBytes = new AtomicLong();
  private final AtomicLong windowHighWaterBytes = new AtomicLong();

  private final LongAdder ownersAllocated = new LongAdder();
  private final LongAdder ownersReleased = new LongAdder();
  private final LongAdder leasesRetained = new LongAdder();
  private final LongAdder leasesReleased = new LongAdder();
  private final LongAdder resizes = new LongAdder();
  private final LongAdder segmentViews = new LongAdder();
  private final LongAdder arenasCreated = new LongAdder();
  private final LongAdder arenasClosed = new LongAdder();
  private final LongAdder arrowWrappers = new LongAdder();
  private final LongAdder pagePins = new LongAdder();
  private final LongAdder pageUnpins = new LongAdder();
  private final LongAdder poolAllocations = new LongAdder();
  private final LongAdder poolReuses = new LongAdder();
  private final LongAdder poolDiscards = new LongAdder();
  private final LongAdder selectionConversions = new LongAdder();
  private final LongAdder selectionConversionMetadataBytes = new LongAdder();
  private final LongAdder compactions = new LongAdder();
  private final LongAdder compactedRows = new LongAdder();
  private final LongAdder compactedBytes = new LongAdder();
  private final LongAdder[] copiedBytes = new LongAdder[CopyReason.values().length];

  private volatile SelectionConversion lastSelectionConversion;

  // Execution-region counters; they stay zero outside the EXECUTION_REGION lifetime mode.
  private final AtomicLong regionChunks = new AtomicLong();
  private final AtomicLong regionBytes = new AtomicLong();
  private final AtomicLong closedUnreleasedBytes = new AtomicLong();
  private final AtomicLong closedUnreleasedHighWaterBytes = new AtomicLong();
  private final AtomicLong[] regionFallbacks = new AtomicLong[RegionFallback.values().length];

  public MemoryMetrics() {
    for (int i = 0; i < copiedBytes.length; i++) {
      copiedBytes[i] = new LongAdder();
    }
    for (int i = 0; i < regionFallbacks.length; i++) {
      regionFallbacks[i] = new AtomicLong();
    }
  }

  /**
   * The execution-region counters of {@link SegmentLifetimeMode#EXECUTION_REGION}: chunks drawn and
   * their bytes, bytes of closed members still reserved until the execution ends with their
   * high-water mark, and allocations that fell back to an owner arena, indexed by {@link
   * RegionFallback#ordinal()}. All zero in the other modes.
   */
  public record RegionSnapshot(
      long chunks,
      long bytes,
      long closedUnreleasedBytes,
      long closedUnreleasedHighWaterBytes,
      long[] fallbacks) {

    /** Allocations that fell back to an owner arena for {@code reason}. */
    public long fallbacks(RegionFallback reason) {
      return fallbacks[reason.ordinal()];
    }
  }

  /** Records one region chunk of {@code bytes} drawn by an execution region. */
  void recordRegionChunk(long bytes) {
    regionChunks.incrementAndGet();
    regionBytes.addAndGet(bytes);
  }

  /**
   * Adjusts the closed-but-unreleased gauge by {@code delta}: positive when a region member closes,
   * negative when its region releases the bytes.
   */
  void addClosedUnreleased(long delta) {
    long after = closedUnreleasedBytes.addAndGet(delta);
    closedUnreleasedHighWaterBytes.accumulateAndGet(after, Math::max);
  }

  /** Records one allocation that used an owner arena instead of the execution region. */
  void recordRegionFallback(RegionFallback reason) {
    regionFallbacks[reason.ordinal()].incrementAndGet();
  }

  /** A snapshot of the execution-region counters. */
  public RegionSnapshot regionSnapshot() {
    long[] fallbacks = new long[regionFallbacks.length];
    for (int i = 0; i < fallbacks.length; i++) {
      fallbacks[i] = regionFallbacks[i].get();
    }
    return new RegionSnapshot(
        regionChunks.get(),
        regionBytes.get(),
        closedUnreleasedBytes.get(),
        closedUnreleasedHighWaterBytes.get(),
        fallbacks);
  }

  /** Reserves {@code bytes} against the governor before allocation. */
  void reserveBytes(long bytes) {
    if (bytes < 0) {
      throw new IllegalArgumentException("negative reservation: " + bytes);
    }
    if (bytes == 0) {
      return;
    }
    long after = reservedBytes.updateAndGet(current -> Math.addExact(current, bytes));
    touchHighWater(after + currentBytes.get());
  }

  /** Converts an outstanding reservation into live allocation bytes after a successful call. */
  void commitReservation(long bytes) {
    if (bytes < 0) {
      throw new IllegalArgumentException("negative reservation: " + bytes);
    }
    if (bytes == 0) {
      return;
    }
    reservedBytes.addAndGet(-bytes);
    long current = currentBytes.updateAndGet(cur -> Math.addExact(cur, bytes));
    touchHighWater(current + reservedBytes.get());
  }

  /** Rolls a reservation back after a failed allocation. */
  void abandonReservation(long bytes) {
    if (bytes < 0) {
      throw new IllegalArgumentException("negative reservation: " + bytes);
    }
    if (bytes == 0) {
      return;
    }
    reservedBytes.addAndGet(-bytes);
  }

  /** Releases live allocation bytes when an allocation is physically released. */
  void releaseBytes(long bytes) {
    if (bytes < 0) {
      throw new IllegalArgumentException("negative release: " + bytes);
    }
    if (bytes == 0) {
      return;
    }
    currentBytes.addAndGet(-bytes);
  }

  /** Adjusts the unused worker-credit gauge by {@code delta}. */
  void addCreditBytes(long delta) {
    creditBytes.addAndGet(delta);
  }

  private void touchHighWater(long total) {
    highWaterBytes.accumulateAndGet(total, Math::max);
    windowHighWaterBytes.accumulateAndGet(total, Math::max);
  }

  /** Records one owner allocation. */
  public void recordOwnerAllocated() {
    ownersAllocated.increment();
  }

  /** Records one physical owner release; called exactly once per allocation. */
  public void recordOwnerReleased() {
    ownersReleased.increment();
  }

  /** Records one lease retain. */
  public void recordLeaseRetained() {
    leasesRetained.increment();
  }

  /** Records one lease release. */
  public void recordLeaseReleased() {
    leasesReleased.increment();
  }

  /** Records one buffer resize. */
  public void recordResize() {
    resizes.increment();
  }

  /** Records one bounded segment view handed out by a lease. */
  public void recordSegmentView() {
    segmentViews.increment();
  }

  /** Records one FFM arena created for a bounded segment scope. */
  void recordArenaCreated() {
    arenasCreated.increment();
  }

  /** Records one FFM arena closed; reconciles with {@link #recordArenaCreated()} at quiescence. */
  void recordArenaClosed() {
    arenasClosed.increment();
  }

  /** Records one Arrow wrapper created at an interop boundary. */
  public void recordArrowWrapper() {
    arrowWrappers.increment();
  }

  /** Records one mapped page pin. */
  public void recordPagePin() {
    pagePins.increment();
  }

  /** Records one mapped page unpin. */
  public void recordPageUnpin() {
    pageUnpins.increment();
  }

  /** Records one pool slot allocation (a slot built fresh instead of reused). */
  public void recordPoolAllocation() {
    poolAllocations.increment();
  }

  /** Records one pool slot reuse. */
  public void recordPoolReuse() {
    poolReuses.increment();
  }

  /** Records one pool buffer discarded by retention policy. */
  public void recordPoolDiscard() {
    poolDiscards.increment();
  }

  /**
   * Records a selection conversion with its source and target forms, the converted position count,
   * and the metadata bytes it cost. Never touches vector data bytes.
   */
  public void recordSelectionConversion(
      Enum<?> sourceForm, Enum<?> targetForm, long selectedCount, long metadataBytes) {
    if (metadataBytes < 0) {
      throw new IllegalArgumentException("negative metadata size: " + metadataBytes);
    }
    selectionConversions.increment();
    selectionConversionMetadataBytes.add(metadataBytes);
    lastSelectionConversion =
        new SelectionConversion(sourceForm, targetForm, selectedCount, metadataBytes);
  }

  /** The most recent {@link #recordSelectionConversion} arguments, for diagnostics. */
  public SelectionConversion lastSelectionConversion() {
    return lastSelectionConversion;
  }

  /**
   * Records one explicit compaction of {@code rows} rows and {@code bytes} copied data bytes.
   * Compaction is the one sanctioned source of {@link CopyReason#COMPACT} copied bytes; conversion
   * and adapter code cannot compact implicitly.
   */
  public void recordCompaction(long rows, long bytes) {
    if (rows < 0 || bytes < 0) {
      throw new IllegalArgumentException("negative compaction: " + rows + " rows, " + bytes);
    }
    compactions.increment();
    compactedRows.add(rows);
    compactedBytes.add(bytes);
    copiedBytes[CopyReason.COMPACT.ordinal()].add(bytes);
  }

  /**
   * Records {@code bytes} copied data bytes attributed to {@code reason}. This is the only path
   * that can increase copied-byte totals, and {@link CopyReason#COMPACT} is rejected here: only an
   * explicit {@link #recordCompaction(long, long)} call may grow the compaction counters.
   */
  public void recordCopy(CopyReason reason, long bytes) {
    if (reason == CopyReason.COMPACT) {
      throw new IllegalArgumentException(
          "COMPACT copied bytes come only from recordCompaction; use recordCompaction");
    }
    if (bytes < 0) {
      throw new IllegalArgumentException("negative copy size: " + bytes);
    }
    copiedBytes[reason.ordinal()].add(bytes);
  }

  /** The owner allocations so far. */
  public long ownersAllocated() {
    return ownersAllocated.sum();
  }

  /** The FFM arenas created so far. */
  public long arenasCreated() {
    return arenasCreated.sum();
  }

  /** The FFM arenas closed so far. */
  public long arenasClosed() {
    return arenasClosed.sum();
  }

  /** The current sum of live allocation bytes. */
  public long currentBytes() {
    return currentBytes.get();
  }

  /** The current sum of outstanding reservations not yet committed or abandoned. */
  public long reservedBytes() {
    return reservedBytes.get();
  }

  /** The current sum of worker credit admitted by the governor and not yet used or returned. */
  public long creditBytes() {
    return creditBytes.get();
  }

  /**
   * The maximum of live-plus-reserved bytes ever observed. Diagnostic only: each update sums two
   * separate atomic reads, so under concurrent reserve, commit, and release it is approximate: it
   * may overstate the true peak (one reservation can be counted in both gauges at once). It is
   * exact for single-threaded use and is never used for admission.
   */
  public long highWaterBytes() {
    return highWaterBytes.get();
  }

  /**
   * Starts a new high-water window at the current live-plus-reserved bytes, for example at the
   * start of one pipeline. Call it only while no other thread allocates (between joined phases).
   */
  public void startHighWaterWindow() {
    windowHighWaterBytes.set(currentBytes.get() + reservedBytes.get());
  }

  /**
   * The maximum of live-plus-reserved bytes since the last {@link #startHighWaterWindow()}, or
   * since creation; approximate under contention exactly as {@link #highWaterBytes()}.
   */
  public long windowHighWaterBytes() {
    return windowHighWaterBytes.get();
  }

  /** An immutable snapshot of every gauge and counter. */
  public Snapshot snapshot() {
    long current = currentBytes.get();
    long reserved = reservedBytes.get();
    long ownersAllocated = this.ownersAllocated.sum();
    long ownersReleased = this.ownersReleased.sum();
    long leasesRetained = this.leasesRetained.sum();
    long leasesReleased = this.leasesReleased.sum();
    long arenasCreated = this.arenasCreated.sum();
    long arenasClosed = this.arenasClosed.sum();
    long decoded = copiedBytes[CopyReason.DECODE.ordinal()].sum();
    long compactCopied = copiedBytes[CopyReason.COMPACT.ordinal()].sum();
    long interop = copiedBytes[CopyReason.INTEROP.ordinal()].sum();
    long spill = copiedBytes[CopyReason.SPILL.ordinal()].sum();
    long grow = copiedBytes[CopyReason.GROW.ordinal()].sum();
    long result = copiedBytes[CopyReason.RESULT.ordinal()].sum();
    long widening = copiedBytes[CopyReason.DECIMAL_WIDENING.ordinal()].sum();
    long intervalNanos = copiedBytes[CopyReason.INTERVAL_NANOS.ordinal()].sum();
    long uuidBytes = copiedBytes[CopyReason.UUID_BYTES.ordinal()].sum();
    return new Snapshot(
        current,
        reserved,
        creditBytes.get(),
        highWaterBytes.get(),
        ownersAllocated,
        ownersReleased,
        ownersAllocated - ownersReleased,
        leasesRetained,
        leasesReleased,
        leasesRetained - leasesReleased,
        resizes.sum(),
        segmentViews.sum(),
        arenasCreated,
        arenasClosed,
        arenasCreated - arenasClosed,
        arrowWrappers.sum(),
        pagePins.sum(),
        pageUnpins.sum(),
        poolAllocations.sum(),
        poolReuses.sum(),
        poolDiscards.sum(),
        selectionConversions.sum(),
        selectionConversionMetadataBytes.sum(),
        compactions.sum(),
        compactedRows.sum(),
        compactedBytes.sum(),
        decoded,
        interop,
        spill,
        grow,
        result,
        widening,
        intervalNanos,
        uuidBytes,
        decoded
            + compactCopied
            + interop
            + spill
            + grow
            + result
            + widening
            + intervalNanos
            + uuidBytes);
  }
}
