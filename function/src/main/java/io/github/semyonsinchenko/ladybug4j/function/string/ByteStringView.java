package io.github.semyonsinchenko.ladybug4j.function.string;

import io.github.semyonsinchenko.ladybug4j.common.memory.BufferLease;
import java.lang.foreign.MemorySegment;

/**
 * A closeable retained view of one bounded byte string. The view owns only its retained lease, not
 * the backing allocation. Every access rechecks the declared range through {@link BufferLease}.
 */
public final class ByteStringView implements AutoCloseable {
  private final BufferLease lease;
  private final long offset;
  private final int length;

  private ByteStringView(BufferLease lease, long offset, int length) {
    this.lease = lease;
    this.offset = offset;
    this.length = length;
  }

  /** Retains {@code authority} independently for the range {@code [offset, offset + length)}. */
  public static ByteStringView retain(BufferLease authority, long offset, int length) {
    if (authority == null) {
      throw new IllegalArgumentException("authority");
    }
    if (length < 0) {
      throw new IllegalArgumentException("negative byte-string length: " + length);
    }
    BufferLease retained = authority.retain();
    try {
      retained.slice(offset, length);
      return new ByteStringView(retained, offset, length);
    } catch (RuntimeException | Error failure) {
      retained.close();
      throw failure;
    }
  }

  public long offset() {
    ensureOpen();
    return offset;
  }

  public int length() {
    ensureOpen();
    return length;
  }

  /** Returns a fresh bounded segment whose lifetime cannot exceed this view's lease. */
  public MemorySegment bytes() {
    return lease.slice(offset, length);
  }

  public boolean isClosed() {
    return lease.isClosed();
  }

  @Override
  public void close() {
    lease.close();
  }

  private void ensureOpen() {
    if (lease.isClosed()) {
      throw new IllegalStateException("byte-string view is closed");
    }
  }
}
