package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.memory.BufferLease;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLimitExceededException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemorySizes;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.ScratchBuffers;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The worker-local page-access frames of one scan state: a fixed budget of {@value
 * SystemConfig#PAGE_SIZE}-byte frames in one governed native allocation, filled by positioned reads
 * through one whole-file {@link PageFile.Lease} taken at construction, and evicted by a clock over
 * unpinned frames. A page read once stays resident until evicted, so a scan reads each page at most
 * once while its working set fits the budget.
 *
 * <p>{@link #pin} validates the page against the caller's page range and the file, returns a frame
 * index, and counts a hit or a read; {@link #page} returns that frame's read-only slice, valid only
 * until the matching {@link #unpin}. Decoders pin a page for one decoded run, never per value. No
 * method takes a monitor, allocates, or touches the file system on a hit, so the class is not
 * thread-safe: one scan state on one worker owns it.
 *
 * <p>Ownership follows the project owner/lease contract: {@link #close()} is idempotent, rejects
 * new pins, and releases the frame memory and the file lease once the last pin is released; a close
 * over outstanding pins records a leak report and defers the release.
 *
 * <p>Lifetime: one scan state ({@code WORKER_LOCAL}).
 */
final class PageFrames implements AutoCloseable {

  /** The default frame budget: 64 frames, 256 KiB. */
  static final int DEFAULT_FRAME_COUNT = 64;

  private static final int EMPTY = -1;

  private final PageFile.Lease lease;
  private final long filePageCount;
  private final MemoryOwner owner;
  private final BufferLease memory;
  private final ByteBuffer[] readBuffers;
  private final MemorySegment[] pageViews;
  private final int[] pageOfFrame;
  private final int[] pinCount;
  private final boolean[] referenced;
  private final int[] tablePages;
  private final int[] tableFrames;
  private final int tableMask;
  private ScanMetrics metrics;
  private MemoryScope ownedScope;
  private List<String> leakReports;
  private int clockHand;
  private int resident;
  private int highWaterResident;
  private int outstandingPins;
  private long evictions;
  private boolean closed;
  private boolean released;

  /**
   * Allocates {@code frameCount} frames through {@code governor}, registered in {@code scope}, and
   * leases the whole file. Counters are recorded into {@code metrics}.
   *
   * @throws MemoryLimitExceededException if the governor denies the frame budget
   */
  PageFrames(
      PageFile file,
      int frameCount,
      MemoryGovernor governor,
      MemoryScope scope,
      ScanMetrics metrics) {
    if (frameCount <= 0) {
      throw new IllegalArgumentException("frame count must be positive: " + frameCount);
    }
    this.metrics = metrics;
    this.filePageCount = file.filePageCount();
    long bytes = (long) frameCount * SystemConfig.PAGE_SIZE;
    PageFile.Lease fileLease = file.leaseWholeFile();
    MemoryOwner frameOwner = null;
    BufferLease frameMemory = null;
    try {
      frameOwner = ScratchBuffers.allocate(bytes, governor, scope);
      frameMemory = frameOwner.lease();
    } catch (RuntimeException | Error failure) {
      if (frameOwner != null) {
        frameOwner.close();
      }
      fileLease.close();
      throw failure;
    }
    this.lease = fileLease;
    this.owner = frameOwner;
    this.memory = frameMemory;
    MemorySegment frames = frameMemory.segment();
    this.readBuffers = new ByteBuffer[frameCount];
    this.pageViews = new MemorySegment[frameCount];
    for (int frame = 0; frame < frameCount; frame++) {
      MemorySegment slice =
          frames.asSlice((long) frame * SystemConfig.PAGE_SIZE, SystemConfig.PAGE_SIZE);
      readBuffers[frame] = slice.asByteBuffer();
      pageViews[frame] = slice.asReadOnly();
    }
    this.pageOfFrame = new int[frameCount];
    Arrays.fill(pageOfFrame, EMPTY);
    this.pinCount = new int[frameCount];
    this.referenced = new boolean[frameCount];
    int tableSize = Integer.highestOneBit(Math.max(4, frameCount * 2 - 1)) << 1;
    this.tablePages = new int[tableSize];
    Arrays.fill(tablePages, EMPTY);
    this.tableFrames = new int[tableSize];
    this.tableMask = tableSize - 1;
  }

  /**
   * Opens frames under a private governor and scope sized exactly for {@code frameCount} frames,
   * for open-time validation and non-hot boundary helpers that read a few pages outside any scan
   * state. Closing the frames closes the private scope.
   */
  static PageFrames transientFrames(PageFile file, int frameCount, ScanMetrics metrics) {
    MemoryGovernor governor =
        new MemoryGovernor(
            MemorySizes.roundedAllocationBytes((long) frameCount * SystemConfig.PAGE_SIZE),
            new MemoryMetrics());
    MemoryScope scope = MemoryScope.create("transient-page-frames", ScopeRole.PAGE_PIN);
    try {
      PageFrames frames = new PageFrames(file, frameCount, governor, scope, metrics);
      frames.ownedScope = scope;
      return frames;
    } catch (RuntimeException | Error failure) {
      scope.close();
      throw failure;
    }
  }

  /** Redirects the counters, for scan states whose per-group accounting object changes. */
  void recordInto(ScanMetrics target) {
    this.metrics = target;
  }

  /**
   * Pins page {@code pageIdx}, reading it into a frame on a miss, and returns the frame index. The
   * page must lie inside {@code allowed} and the file.
   *
   * @throws FormatException if the page is outside {@code allowed} or the file, or the read is
   *     short
   * @throws MemoryLimitExceededException if every frame is pinned
   */
  int pin(int pageIdx, PageRange allowed) {
    if (closed) {
      throw new IllegalStateException("page frames are closed; no new pins");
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
    metrics.recordPagePin();
    int frame = lookup(pageIdx);
    if (frame != EMPTY) {
      metrics.recordPageHit();
      pinCount[frame]++;
      referenced[frame] = true;
      outstandingPins++;
      return frame;
    }
    frame = victim();
    if (frame == EMPTY) {
      throw new MemoryLimitExceededException(
          "page-access budget of "
              + pageOfFrame.length
              + " frames ("
              + (long) pageOfFrame.length * SystemConfig.PAGE_SIZE
              + " bytes) is exhausted: every frame is pinned while page "
              + pageIdx
              + " is requested");
    }
    if (pageOfFrame[frame] != EMPTY) {
      remove(pageOfFrame[frame]);
      pageOfFrame[frame] = EMPTY;
      resident--;
      evictions++;
      metrics.recordPageEviction();
    }
    ByteBuffer buffer = readBuffers[frame];
    buffer.clear();
    lease.readPage(pageIdx, buffer);
    pageOfFrame[frame] = pageIdx;
    insert(pageIdx, frame);
    resident++;
    if (resident > highWaterResident) {
      highWaterResident = resident;
    }
    pinCount[frame] = 1;
    referenced[frame] = true;
    outstandingPins++;
    metrics.recordPageRead();
    metrics.recordBytesRead(SystemConfig.PAGE_SIZE);
    return frame;
  }

  /** The read-only page bytes of a pinned frame; valid only until the matching unpin. */
  MemorySegment page(int frame) {
    return pageViews[frame];
  }

  /** Releases one pin of {@code frame}. */
  void unpin(int frame) {
    if (pinCount[frame] <= 0) {
      throw new IllegalStateException("frame " + frame + " is not pinned");
    }
    pinCount[frame]--;
    outstandingPins--;
    if (closed && outstandingPins == 0) {
      release();
    }
  }

  /** The number of frames in the budget. */
  int frameCount() {
    return pageOfFrame.length;
  }

  /** Frames currently holding a page. */
  int residentFrames() {
    return resident;
  }

  /** The most frames ever resident at once. */
  int highWaterResidentFrames() {
    return highWaterResident;
  }

  /** Frames evicted to make room for another page. */
  long evictions() {
    return evictions;
  }

  /** Pins not yet released. */
  int outstandingPins() {
    return outstandingPins;
  }

  /** Whether the frame memory and file lease have been released. */
  boolean isReleased() {
    return released;
  }

  /** Returns and clears the recorded leak reports. */
  List<String> drainLeakReports() {
    if (leakReports == null) {
      return List.of();
    }
    List<String> drained = List.copyOf(leakReports);
    leakReports.clear();
    return drained;
  }

  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    if (outstandingPins == 0) {
      release();
    } else {
      if (leakReports == null) {
        leakReports = new ArrayList<>(1);
      }
      leakReports.add(
          "page frames closed with " + outstandingPins + " outstanding pin(s); release deferred");
    }
  }

  private void release() {
    if (released) {
      return;
    }
    released = true;
    try {
      memory.close();
      owner.close();
    } finally {
      lease.close();
      if (ownedScope != null) {
        ownedScope.close();
      }
    }
  }

  /** Clock over unpinned frames: empty frames first, then the first unreferenced one. */
  private int victim() {
    int frames = pageOfFrame.length;
    for (int step = 0; step < 2 * frames; step++) {
      int frame = clockHand;
      clockHand = frame + 1 == frames ? 0 : frame + 1;
      if (pinCount[frame] != 0) {
        continue;
      }
      if (pageOfFrame[frame] == EMPTY || !referenced[frame]) {
        return frame;
      }
      referenced[frame] = false;
    }
    return EMPTY;
  }

  private int lookup(int pageIdx) {
    int slot = hash(pageIdx);
    while (tablePages[slot] != EMPTY) {
      if (tablePages[slot] == pageIdx) {
        return tableFrames[slot];
      }
      slot = (slot + 1) & tableMask;
    }
    return EMPTY;
  }

  private void insert(int pageIdx, int frame) {
    int slot = hash(pageIdx);
    while (tablePages[slot] != EMPTY) {
      slot = (slot + 1) & tableMask;
    }
    tablePages[slot] = pageIdx;
    tableFrames[slot] = frame;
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
        tableFrames[hole] = tableFrames[next];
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
