package io.github.semyonsinchenko.ladybug4j.common.memory;

import io.github.semyonsinchenko.ladybug4j.common.memory.internal.ArrowSegments;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.arrow.memory.ArrowBuf;
import org.apache.arrow.memory.BufferAllocator;

/**
 * The memory of one execution in {@link SegmentLifetimeMode#EXECUTION_REGION} mode: one shared
 * arena per execution, and buffers that are bounded slices of region chunks. A chunk is one Arrow
 * buffer reserved through the governor (or the allocating worker's credit); each slice is zeroed
 * when it is handed out, and no slice is handed out twice, so every slice reads as a zeroed buffer.
 * Each allocating thread bumps its own cursor, so a slice costs no lock and no atomic.
 *
 * <p>Region members keep a {@link MemoryOwner} as their logical authority. Closing a member's last
 * authority only adds its bytes to the closed-but-unreleased gauge: the bytes stay reserved and
 * allocated until {@link #close()}, which closes the arena (one handshake), then drops every
 * chunk's Arrow reference, then returns the bytes to the governor. Because the arena closes before
 * any chunk is freed, a saved slice segment fails after the execution ends and never reads released
 * memory.
 *
 * <p>Spillable state of a {@link MemoryScope#markSpillUnit() spill-unit scope} joins the region as
 * a {@link SpillUnit} instead: one arena per unit, whose bytes return when the unit's scope has
 * closed and its last member is released, so a spilled run returns its memory before the execution
 * ends. Unit members are capped by the bytes handed out to units not yet closed (the settings' unit
 * cap, and a quarter of it for grown members), not by the region's own cap.
 *
 * <p>Lifetime: created by its {@link MemoryGovernor} and closed by {@link MemoryGovernor#close()}
 * after the execution's scopes closed ({@code EXECUTION_GLOBAL}). If members are still open then,
 * the region is left allocated and accounted as a leak, because a worker that was never joined may
 * still use it.
 */
public final class ExecutionRegion {

  /** Slices start at 64-byte offsets, as group members do. */
  static final long SLICE_ALIGNMENT = 64;

  /** The grown members of open spill units may hold this share of the unit cap. */
  static final long UNIT_GROWTH_CAP_SHARE = 4;

  /**
   * The region's sizes: {@code chunkBytes} per region chunk (a power of two in [64 KiB, 1 MiB]),
   * first allocations of at least {@code sizeThresholdBytes} use an owner arena, and so does every
   * allocation once the member bytes the region handed out, open or closed, reach {@code capBytes}
   * (a grown replacement once it would pass it). Spill units may hold {@code unitCapBytes} of
   * member bytes, open or closed, until they close; past it a spillable buffer uses an owner arena.
   */
  public record Settings(
      long chunkBytes, long sizeThresholdBytes, long capBytes, long unitCapBytes) {

    public static final long DEFAULT_CHUNK_BYTES = 256L << 10;
    public static final long MIN_CHUNK_BYTES = 64L << 10;
    public static final long MAX_CHUNK_BYTES = 1L << 20;
    public static final long DEFAULT_SIZE_THRESHOLD_BYTES = 1L << 20;
    public static final long MIN_CAP_BYTES = 64L << 20;

    public Settings {
      if (chunkBytes < MIN_CHUNK_BYTES
          || chunkBytes > MAX_CHUNK_BYTES
          || Long.bitCount(chunkBytes) != 1) {
        throw new IllegalArgumentException(
            "region chunk size "
                + chunkBytes
                + " is not a power of two in ["
                + MIN_CHUNK_BYTES
                + ", "
                + MAX_CHUNK_BYTES
                + "]");
      }
      if (sizeThresholdBytes <= 0) {
        throw new IllegalArgumentException("region size threshold " + sizeThresholdBytes);
      }
      if (capBytes < 0) {
        throw new IllegalArgumentException("negative region cap " + capBytes);
      }
      if (unitCapBytes < 0) {
        throw new IllegalArgumentException("negative spill-unit cap " + unitCapBytes);
      }
    }

    /**
     * The default sizes for an execution whose effective limit is {@code limitBytes}: 256 KiB
     * chunks, a 1 MiB size threshold, a cap of {@code max(64 MiB, limitBytes / 4)}, and a unit cap
     * of {@code limitBytes / 4}. The unit cap has no floor: the bytes of closed unit members stay
     * reserved until their unit closes and leave the query's later spillable state less room, so
     * under a limit below 256 MiB they must not reach the region cap's 64 MiB.
     */
    public static Settings defaults(long limitBytes) {
      long quarter = Math.max(0, limitBytes) / 4;
      return new Settings(
          DEFAULT_CHUNK_BYTES,
          DEFAULT_SIZE_THRESHOLD_BYTES,
          Math.max(MIN_CAP_BYTES, quarter),
          quarter);
    }
  }

  /** One thread's bump position; touched only by that thread until the region closes. */
  private static final class Cursor {
    MemorySegment chunk;
    long next;
  }

  private final MemoryGovernor governor;
  private final MemoryMetrics metrics;
  private final Settings settings;

  // Each allocating thread's cursor. The region never outlives its execution, so entries of pooled
  // threads become stale with the region and are expunged by later executions' lookups.
  private final ThreadLocal<Cursor> cursors = ThreadLocal.withInitial(Cursor::new);

  // Every member byte handed out, open or closed. Slices are never handed out twice, so this bounds
  // what the region can retain until the execution ends; it is the authority for the cap.
  private final AtomicLong handedOutBytes = new AtomicLong();

  // The authority for the leak check; the metrics gauge mirrors it for reporting.
  private final AtomicLong closedUnreleasedBytes = new AtomicLong();

  // Every member byte handed out to spill units that have not closed yet, open or closed, and the
  // grown members' part of it; the authorities for the units' caps. A unit's bytes leave them when
  // the unit closes.
  private final AtomicLong unitBytes = new AtomicLong();
  private final AtomicLong unitGrownBytes = new AtomicLong();

  // Guarded by this: the chunks drawn, the lazily created arena, and the open spill units.
  private final List<ArrowBuf> chunks = new ArrayList<>();
  private final List<SpillUnit> units = new ArrayList<>();
  private Arena arena;
  private long chunkBytesReserved;
  private boolean leaked;

  private volatile boolean closed;

  ExecutionRegion(MemoryGovernor governor, Settings settings) {
    this.governor = governor;
    this.metrics = governor.metrics();
    this.settings = settings;
  }

  /** The region's sizes. */
  public Settings settings() {
    return settings;
  }

  /**
   * Why an allocation of {@code target} bytes must use an owner arena, or {@code null} when it
   * becomes a region slice. The cap counts the member bytes handed out, open ones too: members
   * still open when only closed bytes reached the cap closed into the region afterwards, and LSQB
   * q7 at SF1 kept twice its 1 GiB cap reserved that way. {@code grown} marks an allocation that
   * replaces a buffer that grew: it stays a region member at any size while the bytes handed out
   * plus {@code target} stay within the cap. Geometric growth then pins at most its final size
   * again until the execution ends, while an owner arena per growth step costs a handshake with
   * every JVM thread when it closes (LDBC q30 closed 20 per execution at SF0.1, growing with
   * scale). Past the cap a grown buffer takes an owner arena ({@link RegionFallback#CAP}).
   */
  RegionFallback fallbackFor(long target, boolean grown) {
    long handedOut = handedOutBytes.get();
    if (grown) {
      return handedOut > settings.capBytes() - target ? RegionFallback.CAP : null;
    }
    if (target >= settings.sizeThresholdBytes()) {
      return RegionFallback.SIZE;
    }
    if (handedOut >= settings.capBytes()) {
      return RegionFallback.CAP;
    }
    return null;
  }

  /**
   * The spill unit of {@code scope} for a member of {@code target} bytes, opened at the scope's
   * first member, or {@code null} when the allocation must use an owner arena ({@link
   * RegionFallback#SPILLABLE}): at or above the size threshold, when the member bytes handed out to
   * units not yet closed would pass the unit cap, when {@code grown} (the replacement of a buffer
   * that grew) and the grown member bytes handed out to those units would pass {@link
   * #unitGrowthCapBytes()}, or when the scope has closed or its unit belongs to another region.
   * Counted bytes leave the caps when their unit closes, or through {@link #unitAllocationFailed}.
   */
  SpillUnit unitFor(MemoryScope scope, long target, boolean grown) {
    if (closed || target >= settings.sizeThresholdBytes()) {
      return null;
    }
    if (unitBytes.addAndGet(target) > settings.unitCapBytes()) {
      unitBytes.addAndGet(-target);
      return null;
    }
    if (grown && unitGrownBytes.addAndGet(target) > unitGrowthCapBytes()) {
      unitAllocationFailed(target, true);
      return null;
    }
    SpillUnit unit = scope.spillUnit(this);
    if (unit == null || unit.region() != this) {
      unitAllocationFailed(target, grown);
      return null;
    }
    return unit;
  }

  /**
   * The most grown member bytes the open spill units may hold: a quarter of the unit cap. A
   * replaced member pins its bytes until its unit closes, which takes room from the query's
   * spillable state: under a tight limit, the more grown bytes the units hold, the more the query
   * spills.
   */
  long unitGrowthCapBytes() {
    return settings.unitCapBytes() / UNIT_GROWTH_CAP_SHARE;
  }

  /** Opens a spill unit for a scope; {@code null} once the region has closed. */
  synchronized SpillUnit openUnit() {
    if (closed) {
      return null;
    }
    SpillUnit unit = new SpillUnit(this, governor);
    units.add(unit);
    return unit;
  }

  /** Called by a unit that closed: its member and grown member bytes leave the caps. */
  void unitClosed(SpillUnit unit, long memberBytes, long grownBytes) {
    unitBytes.addAndGet(-memberBytes);
    unitGrownBytes.addAndGet(-grownBytes);
    synchronized (this) {
      units.remove(unit);
    }
  }

  /** Returns the cap bytes {@link #unitFor} counted for an allocation that did not join a unit. */
  void unitAllocationFailed(long target, boolean grown) {
    unitBytes.addAndGet(-target);
    if (grown) {
      unitGrownBytes.addAndGet(-target);
    }
  }

  /**
   * A zeroed slice of {@code target} bytes at a 64-byte offset, scoped to the execution arena. A
   * request larger than one chunk gets a chunk of its own. Chunks are reserved through {@code
   * credit} when it is not {@code null}, else through the governor.
   *
   * @throws IllegalStateException if the region has closed
   * @throws RegionChunkDenied if the query's limit or the budget denies a new chunk; nothing
   *     changed
   */
  MemorySegment allocate(BufferAllocator allocator, long target, WorkerMemoryCredit credit) {
    if (closed) {
      throw new IllegalStateException("execution region is closed");
    }
    Cursor cursor = cursors.get();
    MemorySegment slice;
    if (target > settings.chunkBytes()) {
      slice = drawChunk(allocator, target, credit);
    } else {
      long offset = cursor.next;
      if (cursor.chunk == null || offset > cursor.chunk.byteSize() - target) {
        cursor.chunk = drawChunk(allocator, settings.chunkBytes(), credit);
        offset = 0;
      }
      slice = cursor.chunk.asSlice(offset, target);
      cursor.next = MemorySizes.checkedAdd(offset, target + SLICE_ALIGNMENT - 1) & -SLICE_ALIGNMENT;
    }
    handedOutBytes.addAndGet(target);
    // Each member is zeroed when handed out, not the whole chunk when drawn: an execution uses a
    // fraction of its 256 KiB chunks, and zero-filling them was 7-10 % of a short query's CPU.
    // Slices never overlap, so every member is still zeroed exactly once.
    slice.fill((byte) 0);
    return slice;
  }

  /**
   * Records that a member of {@code bytes} lost its last authority: its bytes stay reserved and are
   * never handed out again until the region closes.
   */
  void memberReleased(long bytes) {
    closedUnreleasedBytes.addAndGet(bytes);
    metrics.addClosedUnreleased(bytes);
  }

  /** The bytes of members not yet released. */
  long openMemberBytes() {
    return handedOutBytes.get() - closedUnreleasedBytes.get();
  }

  /**
   * Ends the region: closes the execution arena, then drops every chunk's Arrow reference, then
   * returns the chunks' bytes to the governor. Idempotent. When members are still open, nothing is
   * released, the region stays accounted as a leak, and the failure is thrown.
   *
   * @throws IllegalStateException if members are still open
   */
  synchronized void close() {
    if (closed && !leaked) {
      return;
    }
    closed = true;
    long open = openMemberBytes();
    for (SpillUnit unit : List.copyOf(units)) {
      open += unit.closeWithRegion();
    }
    if (open != 0) {
      leaked = true;
      throw new IllegalStateException(
          "execution region closed with "
              + open
              + " bytes of open members; its "
              + chunks.size()
              + " chunks of "
              + chunkBytesReserved
              + " bytes stay allocated and accounted as leaked");
    }
    leaked = false;
    if (arena != null) {
      arena.close();
      arena = null;
      metrics.recordArenaClosed();
      governor.arenaCensus().closed(ArenaReason.EXECUTION_REGION, null);
    }
    long released = chunkBytesReserved;
    chunkBytesReserved = 0;
    RuntimeException failure = RegionChunks.closeAll(chunks);
    chunks.clear();
    handedOutBytes.set(0);
    metrics.addClosedUnreleased(-closedUnreleasedBytes.getAndSet(0));
    governor.releaseAllocation(released);
    if (failure != null) {
      throw failure;
    }
  }

  /** Reserves, allocates, and records one chunk of {@code bytes}; returns its segment. */
  private MemorySegment drawChunk(
      BufferAllocator allocator, long bytes, WorkerMemoryCredit credit) {
    ArrowBuf chunk = RegionChunks.draw(governor, allocator, bytes, credit);
    long target = chunk.capacity();
    MemorySegment segment;
    synchronized (this) {
      if (closed) {
        chunk.close();
        governor.releaseAllocation(target);
        throw new IllegalStateException("execution region is closed");
      }
      if (arena == null) {
        arena = Arena.ofShared();
        metrics.recordArenaCreated();
        governor.arenaCensus().opened(ArenaReason.EXECUTION_REGION, null);
      }
      segment = ArrowSegments.boundedSegment(chunk, arena);
      chunks.add(chunk);
      chunkBytesReserved += target;
    }
    metrics.recordRegionChunk(target);
    return segment;
  }
}
