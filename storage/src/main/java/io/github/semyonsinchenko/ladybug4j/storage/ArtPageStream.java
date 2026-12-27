package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexMetrics;

/**
 * Bounded random-access stream over the exact {@code treeSize} bytes of one ART tree. The tree
 * usually occupies fewer pages than allocated; reads stop at the logical end, never at the page
 * boundary, and a read that crosses a page boundary continues on the next tree page.
 *
 * <p>The page buffer is borrowed from the caller (a worker's {@link IndexReadContext} or a loader);
 * the stream holds one page lease for its lifetime and closes it exactly once.
 */
final class ArtPageStream implements AutoCloseable {

  private static final int MAX_PREFIX_BYTES = 1 << 20;
  private static final int MAX_OFFSET_COUNT = 1 << 20;

  private final PageFile.Lease lease;
  private final long treeSize;
  private final IndexMetrics metrics;
  private final MemoryScope scope;
  private final byte[] page;
  private int currentPage = -1;
  private long position;

  ArtPageStream(
      PageFile file,
      ArtIndexLayout layout,
      IndexMetrics metrics,
      MemoryScope scope,
      byte[] pageBuffer) {
    if (pageBuffer == null || pageBuffer.length < NativeFormat.PAGE_SIZE) {
      throw new IllegalArgumentException("ART page buffer must hold one page");
    }
    this.page = pageBuffer;
    this.lease = file.lease(layout.treePages());
    this.treeSize = layout.treeSize();
    this.metrics = metrics;
    this.scope = scope;
  }

  long position() {
    return position;
  }

  long remaining() {
    return treeSize - position;
  }

  void seek(long newPosition) {
    if (newPosition < 0 || newPosition > treeSize) {
      throw new FormatException("ART stream seek " + newPosition + " leaves tree size " + treeSize);
    }
    position = newPosition;
  }

  int readByte() {
    if (position >= treeSize) {
      throw new FormatException("ART stream ended at " + position + " of " + treeSize);
    }
    ensurePage();
    int inPage = (int) (position % NativeFormat.PAGE_SIZE);
    position++;
    return page[inPage] & 0xFF;
  }

  long readLongLittleEndian() {
    long value = 0;
    for (int i = 0; i < 8; i++) {
      value |= (long) readByte() << (i * 8);
    }
    return value;
  }

  long readVarUint() {
    long value = 0;
    int shift = 0;
    int count = 0;
    while (true) {
      int b = readByte();
      value |= (long) (b & 0x7F) << shift;
      if ((b & 0x80) == 0) {
        return value;
      }
      shift += 7;
      if (shift > 63 || ++count > 9) {
        throw new FormatException("ART varuint exceeds 64 bits at " + position);
      }
    }
  }

  /** Reads {@code length} prefix bytes into {@code destination} at {@code offset}. */
  void readInto(byte[] destination, int offset, int length) {
    if (length < 0 || length > MAX_PREFIX_BYTES || length > remaining()) {
      throw new FormatException(
          "ART prefix length " + length + " leaves " + remaining() + " bytes");
    }
    for (int i = 0; i < length; i++) {
      destination[offset + i] = (byte) readByte();
    }
  }

  void skip(long length) {
    if (length < 0 || length > remaining()) {
      throw new FormatException("ART skip " + length + " leaves " + remaining() + " bytes");
    }
    position += length;
  }

  void readOffsetsInto(long[] destination, int count) {
    if (count < 0 || count > MAX_OFFSET_COUNT) {
      throw new FormatException("ART offset count " + count + " is out of bounds");
    }
    for (int i = 0; i < count; i++) {
      destination[i] = readVarUint();
    }
  }

  void checkCancellation() {
    IndexCancellation.check(scope);
  }

  private void ensurePage() {
    int pageWithin = (int) (position / NativeFormat.PAGE_SIZE);
    if (pageWithin != currentPage) {
      lease.readPage(pageWithin, page, 0);
      metrics.recordPageRead();
      currentPage = pageWithin;
    }
  }

  @Override
  public void close() {
    lease.close();
  }

  @Override
  public String toString() {
    return "ArtPageStream[position=" + position + ", size=" + treeSize + "]";
  }

  static int maxOffsetCount() {
    return MAX_OFFSET_COUNT;
  }

  static int maxPrefixBytes() {
    return MAX_PREFIX_BYTES;
  }
}
