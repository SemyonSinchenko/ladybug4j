package io.github.semyonsinchenko.ladybug4j.common.memory;

import io.github.semyonsinchenko.ladybug4j.common.memory.internal.ArrowSegments;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;
import org.apache.arrow.memory.ArrowBuf;
import org.apache.arrow.memory.BufferAllocator;

/**
 * The memory of one client-result stream in {@link SegmentLifetimeMode#RESULT_STREAM_REGION} mode:
 * the stream's buffers (its result batches, their growth, and the buffers an Arrow export allocates
 * for them) are bounded slices of region chunks that share one shared arena per epoch. A slice is
 * zeroed when it is handed out and never handed out twice.
 *
 * <p>Region members keep a {@link MemoryOwner} as their logical authority, and unlike execution
 * region members they can be published: a publication retain takes an Arrow reference on the
 * member's chunk, restricted to the member's range. Closing a member's last authority (a batch
 * close, or the release callback of the last Arrow array that views it) only marks its slice
 * closed: its bytes stay reserved until its epoch closes.
 *
 * <p>Epochs bound what released members pin. When the current epoch's closed-but-unreleased bytes
 * reach the retention cap, the next allocation retires it and opens a new epoch (its arena counted
 * as {@link ArenaReason#RESULT_RETENTION_CAP}); a retired epoch closes as soon as its last member
 * is released. The current epoch closes with the region. Closing an epoch closes its arena (one
 * handshake with every JVM thread), then drops its chunks' Arrow references, then returns the bytes
 * to the governor, so a saved slice segment fails after its epoch closed and never reads released
 * memory. A stream whose consumer releases its batches as it goes therefore closes about one arena
 * per retention cap of result bytes, never one per batch or per buffer.
 *
 * <p>Threading: allocation and release run on any thread and synchronize on this region for
 * bookkeeping only; chunks are drawn from the governor, which may wait for budget, outside the
 * monitor, so a release never waits behind an allocation's budget wait. An epoch closes on the
 * thread that releases its last member (for example an Arrow release callback thread), outside the
 * monitor; it never calls back into the consumer.
 *
 * <p>Lifetime: created by its {@link MemoryGovernor} and closed by {@link MemoryGovernor#close()},
 * which the result's holder calls after the stream ended or closed and every batch and export was
 * released ({@code EXECUTION_GLOBAL}). If members are still open then, their epochs stay allocated
 * and accounted as a leak.
 */
public final class ResultStreamRegion {

  /**
   * The region's sizes: {@code chunkBytes} per region chunk once a stream's chunks grew to it from
   * {@link ResultStreamRegion#FIRST_CHUNK_BYTES} by doubling (a power of two in [64 KiB, 1 MiB]);
   * an epoch retires once its closed-but-unreleased bytes reach {@code retentionCapBytes}, and a
   * request of at least {@code retentionCapBytes} uses an owner arena ({@link
   * RegionFallback#SIZE}). A request larger than a chunk gets a chunk of its own in the epoch.
   */
  public record Settings(long chunkBytes, long retentionCapBytes) {

    public static final long DEFAULT_CHUNK_BYTES = ExecutionRegion.Settings.MIN_CHUNK_BYTES;
    public static final long MAX_RETENTION_CAP_BYTES = 64L << 20;

    public Settings {
      if (chunkBytes < ExecutionRegion.Settings.MIN_CHUNK_BYTES
          || chunkBytes > ExecutionRegion.Settings.MAX_CHUNK_BYTES
          || Long.bitCount(chunkBytes) != 1) {
        throw new IllegalArgumentException(
            "result region chunk size "
                + chunkBytes
                + " is not a power of two in ["
                + ExecutionRegion.Settings.MIN_CHUNK_BYTES
                + ", "
                + ExecutionRegion.Settings.MAX_CHUNK_BYTES
                + "]");
      }
      if (retentionCapBytes < chunkBytes) {
        throw new IllegalArgumentException(
            "result region retention cap " + retentionCapBytes + " is below one chunk");
      }
    }

    /**
     * The default sizes for a result whose limit is {@code limitBytes}: 64 KiB chunks, so a one-row
     * result reserves one small chunk, and a retention cap of a quarter of the limit, between one
     * chunk and 64 MiB.
     */
    public static Settings defaults(long limitBytes) {
      long cap = Math.min(MAX_RETENTION_CAP_BYTES, Math.max(0, limitBytes) / 4);
      return new Settings(DEFAULT_CHUNK_BYTES, Math.max(DEFAULT_CHUNK_BYTES, cap));
    }
  }

  /**
   * The first bump chunk of a stream. Chunks then double up to {@link Settings#chunkBytes()}, so a
   * one-row result reserves and allocates a few KiB, as a per-owner result did, instead of a whole
   * chunk per stream (change 135.20 gate: LDBC q29, a one-row result, paid about 17 us more per
   * execution on AWS with a 64 KiB first chunk).
   */
  public static final long FIRST_CHUNK_BYTES = 4L << 10;

  /** One member's bytes: its epoch, the chunk that backs it, and its range in that chunk. */
  record Slice(Epoch epoch, ArrowBuf chunk, long offset, MemorySegment segment) {}

  /** One shared arena and the chunks scoped to it; guarded by the region's monitor. */
  final class Epoch {
    private final ArenaReason reason;
    private final Arena arena;
    private final List<ArrowBuf> chunks = new ArrayList<>();
    private long chunkBytesReserved;
    private ArrowBuf bumpChunk;
    private MemorySegment bumpSegment;
    private long next;
    private long openBytes;
    private long closedBytes;
    private boolean retired;
    private boolean closed;

    private Epoch(ArenaReason reason) {
      this.reason = reason;
      this.arena = Arena.ofShared();
      metrics.recordArenaCreated();
      governor.arenaCensus().opened(reason, null);
    }

    /** Records that a member of {@code bytes} lost its last authority. */
    void memberReleased(long bytes) {
      ResultStreamRegion.this.memberReleased(this, bytes);
    }
  }

  private final MemoryGovernor governor;
  private final MemoryMetrics metrics;
  private final Settings settings;

  // Guarded by this: the epochs not closed yet (the current one last) and the region's state.
  private final List<Epoch> epochs = new ArrayList<>();
  private Epoch current;
  private int epochsOpened;
  private long nextChunkBytes = FIRST_CHUNK_BYTES;
  private boolean closed;
  private boolean leaked;

  ResultStreamRegion(MemoryGovernor governor, Settings settings) {
    this.governor = governor;
    this.metrics = governor.metrics();
    this.settings = settings;
  }

  /** The region's sizes. */
  public Settings settings() {
    return settings;
  }

  /** The epochs whose arena is still open; for tests and diagnostics. */
  public synchronized int openEpochs() {
    return epochs.size();
  }

  /** The bytes of members not yet released; for tests and diagnostics. */
  public synchronized long openMemberBytes() {
    long open = 0;
    for (Epoch epoch : epochs) {
      open += epoch.openBytes;
    }
    return open;
  }

  /**
   * Why an allocation of {@code target} bytes must use an owner arena, or {@code null} when it
   * becomes a region slice.
   */
  RegionFallback fallbackFor(long target) {
    return target >= settings.retentionCapBytes() ? RegionFallback.SIZE : null;
  }

  /**
   * A zeroed slice of {@code target} bytes at a 64-byte offset, scoped to the current epoch's
   * arena. Chunks are reserved through {@code credit} when it is not {@code null}, else through the
   * governor.
   *
   * @throws IllegalStateException if the region has closed
   * @throws RegionChunkDenied if the limit or the budget denies a new chunk; nothing changed
   */
  Slice allocate(BufferAllocator allocator, long target, WorkerMemoryCredit credit) {
    Slice slice;
    Epoch retiredEmpty;
    long growTo;
    synchronized (this) {
      ensureOpen();
      retiredEmpty = rollIfCapped();
      slice = target <= settings.chunkBytes() ? bump(target) : null;
      growTo = nextChunkBytes;
    }
    if (retiredEmpty != null) {
      closeEpoch(retiredEmpty);
    }
    if (slice == null) {
      // Drawn outside the monitor: the governor may wait for budget, and releases must not wait.
      long chunkBytes = target > settings.chunkBytes() ? target : Math.max(target, growTo);
      ArrowBuf chunk = RegionChunks.draw(governor, allocator, chunkBytes, credit);
      synchronized (this) {
        if (closed) {
          chunk.close();
          governor.releaseAllocation(chunk.capacity());
          throw new IllegalStateException("result stream region is closed");
        }
        Epoch epoch = currentEpoch();
        MemorySegment segment = ArrowSegments.boundedSegment(chunk, epoch.arena);
        epoch.chunks.add(chunk);
        epoch.chunkBytesReserved += chunk.capacity();
        if (target > settings.chunkBytes()) {
          slice = new Slice(epoch, chunk, 0, segment.asSlice(0, target));
          epoch.openBytes += target;
        } else {
          epoch.bumpChunk = chunk;
          epoch.bumpSegment = segment;
          epoch.next = 0;
          slice = bump(target);
          nextChunkBytes =
              Math.min(settings.chunkBytes(), Math.max(nextChunkBytes, chunk.capacity()) * 2);
        }
      }
      metrics.recordRegionChunk(chunk.capacity());
    }
    // Zeroed outside the monitor: the slice's open bytes keep its epoch, and so its chunk, alive.
    slice.segment().fill((byte) 0);
    return slice;
  }

  /**
   * Ends the region: closes every remaining epoch's arena, then drops its chunks' Arrow references,
   * then returns their bytes to the governor. Idempotent. When members are still open, nothing is
   * released, the region stays accounted as a leak, and the failure is thrown.
   *
   * @throws IllegalStateException if members are still open
   */
  void close() {
    List<Epoch> closing;
    synchronized (this) {
      if (closed && !leaked) {
        return;
      }
      closed = true;
      long open = openMemberBytes();
      if (open != 0) {
        leaked = true;
        long reserved = 0;
        for (Epoch epoch : epochs) {
          reserved += epoch.chunkBytesReserved;
        }
        throw new IllegalStateException(
            "result stream region closed with "
                + open
                + " bytes of open members; its "
                + epochs.size()
                + " epochs of "
                + reserved
                + " bytes stay allocated and accounted as leaked");
      }
      leaked = false;
      closing = new ArrayList<>(epochs);
      for (Epoch epoch : closing) {
        epoch.closed = true;
      }
      epochs.clear();
      current = null;
    }
    RuntimeException failure = null;
    for (Epoch epoch : closing) {
      try {
        closeEpoch(epoch);
      } catch (RuntimeException closeFailure) {
        if (failure == null) {
          failure = closeFailure;
        } else {
          failure.addSuppressed(closeFailure);
        }
      }
    }
    if (failure != null) {
      throw failure;
    }
  }

  private void memberReleased(Epoch epoch, long bytes) {
    Epoch closing = null;
    synchronized (this) {
      epoch.openBytes -= bytes;
      epoch.closedBytes += bytes;
      if (epoch.retired && epoch.openBytes == 0 && !epoch.closed) {
        epoch.closed = true;
        epochs.remove(epoch);
        closing = epoch;
      }
    }
    metrics.addClosedUnreleased(bytes);
    if (closing != null) {
      closeEpoch(closing);
    }
  }

  /**
   * Retires the current epoch when its closed-but-unreleased bytes reached the retention cap; the
   * next allocation opens a new one. Returns the retired epoch when no member keeps it open, so the
   * caller closes it outside the monitor. Callers hold the monitor.
   */
  private Epoch rollIfCapped() {
    if (current == null || current.closedBytes < settings.retentionCapBytes()) {
      return null;
    }
    Epoch retired = current;
    retired.retired = true;
    current = null;
    if (retired.openBytes != 0) {
      return null;
    }
    retired.closed = true;
    epochs.remove(retired);
    return retired;
  }

  /** A slice of the current epoch's bump chunk, or {@code null}; callers hold the monitor. */
  private Slice bump(long target) {
    Epoch epoch = current;
    if (epoch == null || epoch.bumpChunk == null) {
      return null;
    }
    long offset = epoch.next;
    if (offset > epoch.bumpSegment.byteSize() - target) {
      return null;
    }
    epoch.next =
        MemorySizes.checkedAdd(offset, target + ExecutionRegion.SLICE_ALIGNMENT - 1)
            & -ExecutionRegion.SLICE_ALIGNMENT;
    epoch.openBytes += target;
    return new Slice(epoch, epoch.bumpChunk, offset, epoch.bumpSegment.asSlice(offset, target));
  }

  /** The current epoch, opened when there is none; callers hold the monitor. */
  private Epoch currentEpoch() {
    if (current == null) {
      current =
          new Epoch(
              epochsOpened == 0
                  ? ArenaReason.RESULT_STREAM_REGION
                  : ArenaReason.RESULT_RETENTION_CAP);
      epochsOpened++;
      epochs.add(current);
    }
    return current;
  }

  /**
   * Closes {@code epoch}'s arena, then its chunks, then returns its bytes. If the arena fails to
   * close, the chunks and their accounting are deliberately leaked: freeing bytes under an open
   * arena would let a saved segment read released memory.
   */
  private void closeEpoch(Epoch epoch) {
    epoch.arena.close();
    metrics.recordArenaClosed();
    governor.arenaCensus().closed(epoch.reason, null);
    RuntimeException failure = RegionChunks.closeAll(epoch.chunks);
    epoch.chunks.clear();
    metrics.addClosedUnreleased(-epoch.closedBytes);
    governor.releaseAllocation(epoch.chunkBytesReserved);
    if (failure != null) {
      throw failure;
    }
  }

  private void ensureOpen() {
    if (closed) {
      throw new IllegalStateException("result stream region is closed");
    }
  }
}
