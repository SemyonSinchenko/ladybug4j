package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;

/**
 * Worker-local scratch and accounting for index reads. A lookup or range scan borrows this
 * context's page buffer, encoded-key buffers, leaf-offset buffer, and ART traversal frames instead
 * of allocating per key, records its counters into {@link #metrics()}, and reports through {@link
 * #truncated()} whether its result cap cut off further visible rows.
 *
 * <p>Lifetime: {@code WORKER_LOCAL}. One worker uses a context at a time; it is not thread-safe and
 * must not be shared between concurrent reads. Scratch is reserved through the memory governor
 * before allocation and grows geometrically; {@link #close()} releases every reservation and is
 * idempotent. A denied growth fails the read with {@link
 * io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLimitExceededException}.
 */
public final class IndexReadContext implements AutoCloseable {

  private static final int INITIAL_KEY_BYTES = 64;
  private static final int INITIAL_OFFSETS = 64;

  private final MemoryGovernor governor;
  private final IndexMetrics metrics = new IndexMetrics();
  private final byte[] page;
  private final long[] primaryPair;
  private byte[] probeKey;
  private byte[] upperKey;
  private byte[] pathKey;
  private long[] offsets;
  private long[] visitedSlots;
  private ArtIndex.RangeFrame[] frames = new ArtIndex.RangeFrame[0];
  private long reservedBytes;
  private boolean truncated;
  private boolean closed;

  /** Creates a context whose scratch is admitted through {@code governor}. */
  public IndexReadContext(MemoryGovernor governor) {
    if (governor == null) {
      throw new IllegalArgumentException("governor");
    }
    this.governor = governor;
    long initial =
        NativeFormat.PAGE_SIZE + 2L * 8 + 3L * INITIAL_KEY_BYTES + 2L * 8 * INITIAL_OFFSETS;
    governor.reserve(initial);
    governor.commitReservation(initial);
    reservedBytes = initial;
    page = new byte[NativeFormat.PAGE_SIZE];
    primaryPair = new long[2];
    probeKey = new byte[INITIAL_KEY_BYTES];
    upperKey = new byte[INITIAL_KEY_BYTES];
    pathKey = new byte[INITIAL_KEY_BYTES];
    offsets = new long[INITIAL_OFFSETS];
    visitedSlots = new long[INITIAL_OFFSETS];
  }

  /**
   * Whether the most recent read on this context stopped at its result cap while at least one more
   * visible row matched. Reset at the start of every read.
   */
  public boolean truncated() {
    return truncated;
  }

  /** The read counters accumulated by this context; worker-local, so snapshots are exact. */
  public IndexMetrics metrics() {
    return metrics;
  }

  /** Native bytes of scratch currently reserved through the governor. */
  public long reservedBytes() {
    return reservedBytes;
  }

  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    governor.releaseAllocation(reservedBytes);
    reservedBytes = 0;
  }

  void begin() {
    if (closed) {
      throw new IllegalStateException("index read context is closed");
    }
    truncated = false;
  }

  void markTruncated() {
    truncated = true;
    metrics.recordTruncation();
  }

  byte[] page() {
    return page;
  }

  long[] primaryPair() {
    return primaryPair;
  }

  byte[] probeKey(int needed) {
    if (needed > probeKey.length) {
      byte[] grown = new byte[admitBytes(probeKey.length, needed, 1, "probe key")];
      probeKey = grown;
    }
    return probeKey;
  }

  byte[] upperKey(int needed) {
    if (needed > upperKey.length) {
      upperKey = new byte[admitBytes(upperKey.length, needed, 1, "upper bound key")];
    }
    return upperKey;
  }

  byte[] pathKey() {
    return pathKey;
  }

  /** Grows the ART path key, preserving its first {@code used} bytes. */
  byte[] pathKey(int needed, int used) {
    if (needed > pathKey.length) {
      byte[] grown = new byte[admitBytes(pathKey.length, needed, 1, "ART path key")];
      System.arraycopy(pathKey, 0, grown, 0, used);
      pathKey = grown;
    }
    return pathKey;
  }

  long[] offsets(int needed) {
    if (needed > offsets.length) {
      offsets = new long[admitBytes(offsets.length, needed, 8, "leaf offsets")];
    }
    return offsets;
  }

  /** Grows the overflow-chain visited set, preserving its first {@code used} entries. */
  long[] visitedSlots(int needed, int used) {
    if (needed > visitedSlots.length) {
      long[] grown = new long[admitBytes(visitedSlots.length, needed, 8, "visited slots")];
      System.arraycopy(visitedSlots, 0, grown, 0, used);
      visitedSlots = grown;
    }
    return visitedSlots;
  }

  /** The reusable ART range frame at stack depth {@code depth}. */
  ArtIndex.RangeFrame frame(int depth) {
    if (depth >= frames.length) {
      int length = Math.max(8, frames.length * 2);
      while (length <= depth) {
        length *= 2;
      }
      ArtIndex.RangeFrame[] grown = new ArtIndex.RangeFrame[length];
      System.arraycopy(frames, 0, grown, 0, frames.length);
      frames = grown;
    }
    ArtIndex.RangeFrame frame = frames[depth];
    if (frame == null) {
      long bytes = ArtIndex.RangeFrame.BYTES;
      governor.reserve(bytes);
      governor.commitReservation(bytes);
      reservedBytes += bytes;
      frame = new ArtIndex.RangeFrame();
      frames[depth] = frame;
    }
    return frame;
  }

  /**
   * Reserves the grown element count through the governor, releases the old reservation, and
   * returns the new length. The new array is admitted before the caller allocates it.
   */
  private int admitBytes(int currentLength, int needed, int elementBytes, String what) {
    long length = Math.max(currentLength, 1);
    while (length < needed) {
      length *= 2;
    }
    if (length > Integer.MAX_VALUE - 8) {
      throw new FormatException(what + " of " + needed + " elements is too large");
    }
    long newBytes = length * elementBytes;
    long oldBytes = (long) currentLength * elementBytes;
    governor.reserve(newBytes);
    governor.commitReservation(newBytes);
    governor.releaseAllocation(oldBytes);
    reservedBytes += newBytes - oldBytes;
    return (int) length;
  }
}
