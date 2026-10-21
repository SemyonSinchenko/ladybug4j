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
  private volatile StringEncodingFact encodingFact;

  private ByteStringView(
      BufferLease lease, long offset, int length, StringEncodingFact encodingFact) {
    this.lease = lease;
    this.offset = offset;
    this.length = length;
    this.encodingFact = encodingFact;
  }

  /** Retains {@code authority} independently with conservative encoding knowledge. */
  public static ByteStringView retain(BufferLease authority, long offset, int length) {
    return retain(authority, offset, length, StringEncodingFact.UNKNOWN);
  }

  /** Package-local producer path for facts established while the producer held the bytes. */
  static ByteStringView retain(
      BufferLease authority, long offset, int length, StringEncodingFact encodingFact) {
    if (authority == null) {
      throw new IllegalArgumentException("authority");
    }
    if (length < 0) {
      throw new IllegalArgumentException("negative byte-string length: " + length);
    }
    if (encodingFact == null) {
      throw new IllegalArgumentException("encodingFact");
    }
    BufferLease retained = authority.retain();
    try {
      retained.slice(offset, length);
      return new ByteStringView(retained, offset, length, encodingFact);
    } catch (RuntimeException | Error failure) {
      retained.close();
      throw failure;
    }
  }

  void acceptConfirmedEncoding(StringEncodingFact confirmed) {
    ensureOpen();
    if (confirmed == null || confirmed == StringEncodingFact.UNKNOWN) {
      throw new IllegalArgumentException("confirmed encoding fact required");
    }
    encodingFact = confirmed;
  }

  public long offset() {
    ensureOpen();
    return offset;
  }

  public int length() {
    ensureOpen();
    return length;
  }

  public StringEncodingFact encodingFact() {
    ensureOpen();
    return encodingFact;
  }

  /** Confirms and memoizes the encoding fact when the producer supplied {@code UNKNOWN}. */
  public StringEncodingFact confirmEncoding() {
    ensureOpen();
    StringEncodingFact current = encodingFact;
    if (current != StringEncodingFact.UNKNOWN) {
      return current;
    }
    synchronized (this) {
      if (encodingFact == StringEncodingFact.UNKNOWN) {
        encodingFact = AsciiVectorKernels.confirmEncoding(bytes(), 0, length);
      }
      return encodingFact;
    }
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
