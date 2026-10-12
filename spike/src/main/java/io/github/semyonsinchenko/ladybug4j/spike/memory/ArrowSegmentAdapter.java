package io.github.semyonsinchenko.ladybug4j.spike.memory;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.Objects;
import org.apache.arrow.memory.ArrowBuf;

/**
 * The sanctioned Arrow-to-FFM boundary established by the stage-01 feasibility spike.
 *
 * <p>The adapter owns the root Arrow reference. A {@link Lease} retains an independent Arrow
 * reference and is the sole authority to use its bounded segment. Closing the owner rejects new
 * leases and releases only the root reference; physical memory remains allocated until the last
 * lease closes. Address extraction and raw-address segment construction occur only in this class.
 */
public final class ArrowSegmentAdapter implements AutoCloseable {

  private final ArrowBuf buffer;
  private final long address;
  private final long capacity;
  private boolean closed;

  private ArrowSegmentAdapter(ArrowBuf buffer, long address, long capacity) {
    this.buffer = buffer;
    this.address = address;
    this.capacity = capacity;
  }

  /** Takes ownership of {@code buffer}. The caller must not close the buffer afterwards. */
  public static ArrowSegmentAdapter own(ArrowBuf buffer) {
    Objects.requireNonNull(buffer, "buffer");
    if (buffer.capacity() == 0) {
      throw new IllegalArgumentException("cannot adapt a zero-length buffer");
    }
    return new ArrowSegmentAdapter(buffer, buffer.memoryAddress(), buffer.capacity());
  }

  /**
   * Retains the Arrow allocation and returns a bounded FFM lease.
   *
   * @throws IllegalStateException if the owner has closed
   */
  public synchronized Lease lease() {
    ensureOpen();
    ArrowBuf retained =
        buffer.getReferenceManager().retain(buffer, buffer.getReferenceManager().getAllocator());
    Arena arena = Arena.ofShared();
    try {
      MemorySegment segment = MemorySegment.ofAddress(address).reinterpret(capacity, arena, null);
      return new Lease(retained, arena, segment, capacity);
    } catch (RuntimeException | Error failure) {
      arena.close();
      retained.close();
      throw failure;
    }
  }

  /** Current Arrow-reported capacity in bytes. */
  public synchronized long capacity() {
    ensureOpen();
    return capacity;
  }

  @Override
  public synchronized void close() {
    if (closed) {
      return;
    }
    closed = true;
    buffer.close();
  }

  private void ensureOpen() {
    if (closed) {
      throw new IllegalStateException("ArrowSegmentAdapter is closed");
    }
  }

  /** A retained, bounded authority to access one Arrow allocation. */
  public static final class Lease implements AutoCloseable {

    private final ArrowBuf retainedBuffer;
    private final Arena arena;
    private final MemorySegment segment;
    private final long capacity;
    private boolean closed;

    private Lease(ArrowBuf retainedBuffer, Arena arena, MemorySegment segment, long capacity) {
      this.retainedBuffer = retainedBuffer;
      this.arena = arena;
      this.segment = segment;
      this.capacity = capacity;
    }

    /** Returns a bounded view over the entire allocation. */
    public synchronized MemorySegment segment() {
      ensureOpen();
      return segment;
    }

    /** Returns a bounded view over {@code [offset, offset + length)}. */
    public synchronized MemorySegment slice(long offset, long length) {
      ensureOpen();
      if (offset < 0 || length < 0 || offset > capacity - length) {
        throw new IndexOutOfBoundsException(
            "view ["
                + offset
                + ", "
                + (offset + length)
                + ") out of bounds for capacity "
                + capacity);
      }
      return segment.asSlice(offset, length);
    }

    @Override
    public synchronized void close() {
      if (closed) {
        return;
      }
      closed = true;
      arena.close();
      retainedBuffer.close();
    }

    private void ensureOpen() {
      if (closed) {
        throw new IllegalStateException("Arrow segment lease is closed");
      }
    }
  }
}
