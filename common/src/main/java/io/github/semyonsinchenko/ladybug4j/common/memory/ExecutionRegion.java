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
 * <p>Lifetime: created by its {@link MemoryGovernor} and closed by {@link MemoryGovernor#close()}
 * after the execution's scopes closed ({@code EXECUTION_GLOBAL}). If members are still open then,
 * the region is left allocated and accounted as a leak, because a worker that was never joined may
 * still use it.
 */
public final class ExecutionRegion {

  /** Slices start at 64-byte offsets, as group members do. */
  static final long SLICE_ALIGNMENT = 64;

  /**
   * The region's sizes: {@code chunkBytes} per region chunk (a power of two in [64 KiB, 1 MiB]),
   * allocations of at least {@code sizeThresholdBytes} use an owner arena, and so does every
   * allocation once the execution's closed-but-unreleased bytes reach {@code capBytes}.
   */
  public record Settings(long chunkBytes, long sizeThresholdBytes, long capBytes) {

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
    }

    /**
     * The default sizes for an execution whose effective limit is {@code limitBytes}: 256 KiB
     * chunks, a 1 MiB size threshold, and a cap of {@code max(64 MiB, limitBytes / 4)}.
     */
    public static Settings defaults(long limitBytes) {
      return new Settings(
          DEFAULT_CHUNK_BYTES,
          DEFAULT_SIZE_THRESHOLD_BYTES,
          Math.max(MIN_CAP_BYTES, Math.max(0, limitBytes) / 4));
    }
  }

  /** One thread's bump position; touched only by that thread until the region closes. */
  private static final class Cursor {
    MemorySegment chunk;
    long next;
    long memberBytes;
  }

  private final MemoryGovernor governor;
  private final MemoryMetrics metrics;
  private final Settings settings;

  // Each allocating thread's cursor. The region never outlives its execution, so entries of pooled
  // threads become stale with the region and are expunged by later executions' lookups.
  private final ThreadLocal<Cursor> cursors = ThreadLocal.withInitial(this::newCursor);

  // The authority for the cap and the leak check; the metrics gauge mirrors it for reporting.
  private final AtomicLong closedUnreleasedBytes = new AtomicLong();

  // Guarded by this: the chunks drawn, every thread's cursor, and the lazily created arena.
  private final List<ArrowBuf> chunks = new ArrayList<>();
  private final List<Cursor> allCursors = new ArrayList<>();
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

  /** Grown buffers of at least this many bytes use an owner arena: half a region chunk. */
  public long growthThresholdBytes() {
    return settings.chunkBytes() / 2;
  }

  /**
   * Why an allocation of {@code target} bytes must use an owner arena, or {@code null} when it
   * becomes a region slice. {@code grown} marks an allocation that replaces a buffer that grew; it
   * uses an owner arena only from {@link #growthThresholdBytes()} on. A smaller grown buffer pins
   * less than the threshold per growing buffer until the execution ends, bounded by the cap, while
   * an owner arena of its own costs a handshake with every JVM thread when it closes (change
   * 135.4).
   */
  RegionFallback fallbackFor(long target, boolean grown) {
    if (grown && target >= growthThresholdBytes()) {
      return RegionFallback.GROWTH;
    }
    if (target >= settings.sizeThresholdBytes()) {
      return RegionFallback.SIZE;
    }
    if (closedUnreleasedBytes.get() >= settings.capBytes()) {
      return RegionFallback.CAP;
    }
    return null;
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
    cursor.memberBytes += target;
    // Each member is zeroed when handed out, not the whole chunk when drawn: an execution uses a
    // fraction of its 256 KiB chunks, and zero-filling them was 7-10 % of a short query's CPU
    // (change 131, design D4). Slices never overlap, so every member is still zeroed exactly once.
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

  /** The bytes of members not yet released; exact once every allocating thread was joined. */
  synchronized long openMemberBytes() {
    long allocated = 0;
    for (Cursor cursor : allCursors) {
      allocated += cursor.memberBytes;
    }
    return allocated - closedUnreleasedBytes.get();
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
    }
    long released = chunkBytesReserved;
    chunkBytesReserved = 0;
    RuntimeException failure = null;
    for (ArrowBuf chunk : chunks) {
      try {
        chunk.close();
      } catch (RuntimeException closeFailure) {
        if (failure == null) {
          failure = closeFailure;
        } else {
          failure.addSuppressed(closeFailure);
        }
      }
    }
    chunks.clear();
    allCursors.clear();
    metrics.addClosedUnreleased(-closedUnreleasedBytes.getAndSet(0));
    governor.releaseAllocation(released);
    if (failure != null) {
      throw failure;
    }
  }

  private synchronized Cursor newCursor() {
    Cursor cursor = new Cursor();
    allCursors.add(cursor);
    return cursor;
  }

  /** Reserves, allocates, and records one chunk of {@code bytes}; returns its segment. */
  private MemorySegment drawChunk(
      BufferAllocator allocator, long bytes, WorkerMemoryCredit credit) {
    long target = allocator.getRoundingPolicy().getRoundedSize(bytes);
    try {
      if (credit != null) {
        credit.reserve(target);
      } else {
        governor.reserve(target);
      }
    } catch (MemoryLimitExceededException denied) {
      // A request smaller than a chunk may still fit the limit as an owner allocation of its own;
      // the caller falls back, and an owner allocation that does not fit is denied as before.
      throw new RegionChunkDenied(denied);
    }
    ArrowBuf chunk;
    try {
      chunk = allocator.buffer(target);
    } catch (RuntimeException | Error failure) {
      governor.abandonReservation(target);
      throw failure;
    }
    if (chunk.capacity() != target) {
      chunk.close();
      governor.abandonReservation(target);
      throw new IllegalStateException(
          "allocator handed out "
              + chunk.capacity()
              + " bytes for a region chunk of "
              + target
              + " bytes");
    }
    governor.commitReservation(target);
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
      }
      segment = ArrowSegments.boundedSegment(chunk, arena);
      chunks.add(chunk);
      chunkBytesReserved += target;
    }
    metrics.recordRegionChunk(target);
    return segment;
  }
}
