package io.github.semyonsinchenko.ladybug4j.common.memory;

import io.github.semyonsinchenko.ladybug4j.common.memory.internal.ArrowSegments;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;
import org.apache.arrow.memory.ArrowBuf;

/**
 * The spillable state of one {@link MemoryScope#markSpillUnit() spill-unit scope} in an {@link
 * ExecutionRegion}: its members are Arrow buffers of their own, reserved and sized exactly as owner
 * allocations, whose segments share one shared arena. A spill unit is the state a consumer spills
 * or drops at once (an accumulate run, a hash-table partition's run), so the unit can return its
 * bytes before the execution ends with one arena close instead of one per buffer.
 *
 * <p>Closing a member's last authority only marks its bytes closed-but-unreleased: they stay
 * reserved and allocated until the unit closes. The unit closes when its scope has closed and its
 * last member is released, on the releasing thread, or when its region ends with no member open: it
 * closes the arena (one handshake), then drops every buffer's Arrow reference, then returns the
 * bytes to the governor, so a saved member segment fails after the unit closed and never reads
 * released memory.
 *
 * <p>Threading: members are added and released on any thread; bookkeeping synchronizes on the unit,
 * and the close runs outside its monitor.
 */
final class SpillUnit {

  private final ExecutionRegion region;
  private final MemoryGovernor governor;
  private final Arena arena;

  // Guarded by this.
  private final List<ArrowBuf> buffers = new ArrayList<>();
  private long reservedBytes;
  private long grownBytes;
  private long openBytes;
  private long closedBytes;
  private boolean scopeClosed;
  private boolean closed;

  SpillUnit(ExecutionRegion region, MemoryGovernor governor) {
    this.region = region;
    this.governor = governor;
    this.arena = Arena.ofShared();
    governor.metrics().recordArenaCreated();
    governor.arenaCensus().opened(ArenaReason.SPILL_UNIT, null);
  }

  ExecutionRegion region() {
    return region;
  }

  /**
   * Takes over {@code buffer}, whose capacity the governor already counts as live, as a new open
   * member, {@code grown} when it replaces a buffer that grew; returns its bounded segment in the
   * unit's arena.
   *
   * @throws IllegalStateException if the unit has closed; the caller keeps the buffer
   */
  synchronized MemorySegment add(ArrowBuf buffer, boolean grown) {
    if (closed) {
      throw new IllegalStateException("spill unit is closed");
    }
    MemorySegment segment = ArrowSegments.boundedSegment(buffer, arena);
    buffers.add(buffer);
    long bytes = buffer.capacity();
    reservedBytes += bytes;
    openBytes += bytes;
    if (grown) {
      grownBytes += bytes;
    }
    return segment;
  }

  /** Records that a member of {@code bytes} lost its last authority. */
  void memberReleased(long bytes) {
    boolean close;
    synchronized (this) {
      openBytes -= bytes;
      closedBytes += bytes;
      close = closeNowLocked();
    }
    governor.metrics().addClosedUnreleased(bytes);
    if (close) {
      release();
    }
  }

  /** Records that the unit's scope closed; the unit closes now when no member is open. */
  void scopeClosed() {
    boolean close;
    synchronized (this) {
      scopeClosed = true;
      close = closeNowLocked();
    }
    if (close) {
      release();
    }
  }

  /**
   * Closes the unit when its region ends: returns 0 after closing it, or its open member bytes,
   * leaving it allocated, when members are still open.
   */
  long closeWithRegion() {
    synchronized (this) {
      if (closed) {
        return 0;
      }
      if (openBytes != 0) {
        return openBytes;
      }
      closed = true;
    }
    release();
    return 0;
  }

  /** Callers hold the monitor; marks the unit closed when it should close now. */
  private boolean closeNowLocked() {
    if (closed || !scopeClosed || openBytes != 0) {
      return false;
    }
    closed = true;
    return true;
  }

  /**
   * Closes the arena, then drops the buffers, then returns their bytes. If the arena fails to
   * close, the buffers and their accounting are deliberately leaked: freeing bytes under an open
   * arena would let a saved segment read released memory.
   */
  private void release() {
    arena.close();
    governor.metrics().recordArenaClosed();
    governor.arenaCensus().closed(ArenaReason.SPILL_UNIT, null);
    RuntimeException failure = RegionChunks.closeAll(buffers);
    buffers.clear();
    governor.metrics().addClosedUnreleased(-closedBytes);
    region.unitClosed(this, reservedBytes, grownBytes);
    governor.releaseAllocation(reservedBytes);
    if (failure != null) {
      throw failure;
    }
  }
}
