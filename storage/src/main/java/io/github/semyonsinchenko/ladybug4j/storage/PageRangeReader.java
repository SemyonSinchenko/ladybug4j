package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.storage.model.PageRange;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * One bounded little-endian virtual byte stream over a header {@link PageRange} of an open {@link
 * PageFile}: page-by-page continuation with absolute source tracking, checked lengths and counts,
 * and hard rejection of reads past the range end. This is the single cold-path input of the catalog
 * and storage-metadata readers; it wraps the pinned version-49 primitive encodings and performs no
 * serialization of its own.
 *
 * <p>Every primitive mirrors the native layout: raw little-endian fields without alignment, {@code
 * std::string} as a {@code uint64} byte length plus UTF-8 bytes, vectors as a {@code uint64} count
 * plus elements, optional values as a one-byte flag, and one-byte enumeration tags. Unsigned 64-bit
 * values keep two's-complement {@code long} form; unsigned 32-bit page indices keep raw {@code int}
 * form. Diagnostics always carry the absolute source location (page index plus in-page offset) of
 * the failing byte.
 *
 * <p>The range content never includes data pages: the reader leases exactly the header-declared
 * range it was opened for and cannot address bytes outside it. Bytes after the decoded section end
 * are unverified page tail: native checkpoint files legitimately carry stale content there (pages
 * are recycled without zeroing), so the readers stop at the exact section end instead of validating
 * the tail. Truncation still fails because every declared length and count is checked against the
 * remaining range.
 *
 * <p>Lifetime: one decode run ({@code BATCH_LOCAL}); the reader holds one page lease and closes it
 * exactly once. The decoded snapshot keeps no reference to the reader.
 */
public final class PageRangeReader implements AutoCloseable {

  /**
   * Pages read per request: catalog and metadata ranges are read 64 KiB at a time, so a remote byte
   * source pays one round trip per window rather than per page.
   */
  static final int WINDOW_PAGES = 16;

  private final PageFile.Lease lease;
  private final PageRange range;
  private final long rangeBytes;
  private final byte[] window;
  // Stream offset of window[0]; -1 when the window holds nothing.
  private long windowStart;
  private int windowFill;
  private long position;
  private boolean closed;

  private PageRangeReader(PageFile.Lease lease, PageRange range) {
    this.lease = lease;
    this.range = range;
    this.rangeBytes = (long) range.numPages() * NativeFormat.PAGE_SIZE;
    this.window = new byte[Math.min(WINDOW_PAGES, range.numPages()) * NativeFormat.PAGE_SIZE];
    this.windowStart = -1;
    this.windowFill = 0;
    this.position = 0;
  }

  /**
   * Opens the bounded stream over {@code range} of {@code file}, leasing the range for the reader's
   * lifetime. The range must be present and inside the file; the caller validated both against the
   * header geometry.
   */
  public static PageRangeReader open(PageFile file, PageRange range) {
    if (range.isAbsent()) {
      throw new FormatException("cannot open a catalog reader over the absent page range");
    }
    return new PageRangeReader(file.lease(range), range);
  }

  /** The page range the reader streams over. */
  public PageRange range() {
    return range;
  }

  /** Bytes consumed from the start of the range. */
  public long position() {
    return position;
  }

  /** Bytes remaining before the declared range end. */
  public long remaining() {
    return rangeBytes - position;
  }

  /** Whether at least one byte remains. */
  public boolean hasRemaining() {
    return position < rangeBytes;
  }

  /** The absolute page index holding the byte at {@code streamOffset}. */
  public int pageAt(long streamOffset) {
    checkOffset(streamOffset);
    return range.startPageIdx() + (int) (streamOffset / NativeFormat.PAGE_SIZE);
  }

  /** The in-page offset of the byte at {@code streamOffset}. */
  public int offsetInPageAt(long streamOffset) {
    checkOffset(streamOffset);
    return (int) (streamOffset % NativeFormat.PAGE_SIZE);
  }

  /** Human-readable absolute source location of {@code streamOffset}, for diagnostics. */
  public String sourceLocation(long streamOffset) {
    if (streamOffset < 0 || streamOffset > rangeBytes) {
      return "stream offset " + streamOffset;
    }
    return "page "
        + (range.startPageIdx() + streamOffset / NativeFormat.PAGE_SIZE)
        + " offset "
        + (streamOffset % NativeFormat.PAGE_SIZE);
  }

  /** Reads one unsigned byte (0-255). */
  public int readU8() {
    requireAvailable(1, "u8");
    return readWindowByte() & 0xFF;
  }

  /**
   * Reads one native {@code bool}: one byte that must be exactly 0 or 1; any other byte is
   * corruption and fails.
   */
  public boolean readBool() {
    int raw = readU8();
    if (raw == 0) {
      return false;
    }
    if (raw == 1) {
      return true;
    }
    throw failAt(position - 1, "invalid bool byte " + raw);
  }

  /** Reads one little-endian unsigned 16-bit integer (0-65535). */
  public int readU16() {
    requireAvailable(2, "u16");
    return (readWindowByte() & 0xFF) | ((readWindowByte() & 0xFF) << 8);
  }

  /** Reads one little-endian signed 16-bit integer. */
  public short readI16() {
    requireAvailable(2, "i16");
    return (short) ((readWindowByte() & 0xFF) | ((readWindowByte() & 0xFF) << 8));
  }

  /**
   * Reads the native optional-value flag and returns whether a value follows. Native writes {@code
   * true} for null/absent and {@code false} for present.
   */
  public boolean readOptionalPresent() {
    return !readBool();
  }

  /** Reads one little-endian signed 32-bit integer. */
  public int readI32() {
    requireAvailable(4, "i32");
    return (readWindowByte() & 0xFF)
        | ((readWindowByte() & 0xFF) << 8)
        | ((readWindowByte() & 0xFF) << 16)
        | ((readWindowByte() & 0xFF) << 24);
  }

  /** Reads one little-endian unsigned 32-bit integer as a non-negative long. */
  public long readU32() {
    return readI32() & 0xFFFFFFFFL;
  }

  /** Reads one little-endian 64-bit integer; native unsigned values keep two's-complement. */
  public long readI64() {
    requireAvailable(8, "i64");
    long value = 0;
    for (int i = 0; i < 8; i++) {
      value |= (readWindowByte() & 0xFFL) << (8 * i);
    }
    return value;
  }

  /** Reads one little-endian unsigned 64-bit integer as two's-complement {@code long}. */
  public long readU64() {
    return readI64();
  }

  /**
   * Reads one native {@code std::string}: a {@code uint64} byte length followed by exactly that
   * many bytes, which must stay inside the range and inside {@code maxBytes} and must decode as
   * well-formed UTF-8. The cap bounds allocation before any byte is copied.
   */
  public String readString(int maxBytes) {
    if (maxBytes < 0) {
      throw new IllegalArgumentException("negative maximum string length " + maxBytes);
    }
    long length = readU64();
    if (Long.compareUnsigned(length, maxBytes) > 0) {
      throw failAt(
          position - 8,
          "string length "
              + Long.toUnsignedString(length)
              + " exceeds the configured maximum of "
              + maxBytes);
    }
    byte[] bytes = readBytes((int) length);
    try {
      return StandardCharsets.UTF_8
          .newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(java.nio.ByteBuffer.wrap(bytes))
          .toString();
    } catch (CharacterCodingException e) {
      throw failAt(
          position - length, "string value is not well-formed UTF-8 (" + length + " bytes)", e);
    }
  }

  /**
   * Reads one native {@code std::string} as raw bytes, for binary payloads such as encoded
   * partition keys that need not be UTF-8. The cap bounds allocation before any byte is copied.
   */
  public byte[] readStringBytes(int maxBytes) {
    if (maxBytes < 0) {
      throw new IllegalArgumentException("negative maximum string length " + maxBytes);
    }
    long length = readU64();
    if (Long.compareUnsigned(length, maxBytes) > 0) {
      throw failAt(
          position - 8,
          "string length "
              + Long.toUnsignedString(length)
              + " exceeds the configured maximum of "
              + maxBytes);
    }
    return readBytes((int) length);
  }

  /**
   * Reads one native vector header: the {@code uint64} element count, checked against the caller's
   * cap and the bytes remaining for elements before any element decode. {@code minimumElementBytes}
   * is the smallest encoded width of one element, including its own mandatory prefix for
   * variable-width values.
   */
  public long readVectorCount(long maxElements, int minimumElementBytes) {
    if (maxElements < 0) {
      throw new IllegalArgumentException("negative maximum vector element count " + maxElements);
    }
    if (minimumElementBytes <= 0) {
      throw new IllegalArgumentException(
          "minimum vector element width must be positive: " + minimumElementBytes);
    }
    long countOffset = position;
    long count = readU64();
    // Unsigned: a u64 count with its high bit set is negative as a long and must not pass.
    if (Long.compareUnsigned(count, maxElements) > 0) {
      throw failAt(
          countOffset,
          "vector element count "
              + Long.toUnsignedString(count)
              + " exceeds the configured maximum of "
              + maxElements);
    }
    long minimumBytes;
    try {
      minimumBytes = Math.multiplyExact(count, (long) minimumElementBytes);
    } catch (ArithmeticException overflow) {
      throw failAt(
          countOffset,
          "vector byte length overflows for "
              + count
              + " elements of at least "
              + minimumElementBytes
              + " bytes",
          overflow);
    }
    if (minimumBytes > remaining()) {
      throw failAt(
          countOffset,
          "truncated input: vector declares "
              + count
              + " elements needing at least "
              + minimumBytes
              + " bytes but only "
              + remaining()
              + " remain");
    }
    return count;
  }

  /** Reads exactly {@code count} raw bytes; the range must hold them. */
  public byte[] readBytes(int count) {
    requireAvailable(count, "bytes");
    byte[] bytes = new byte[count];
    int filled = 0;
    while (filled < count) {
      int inWindow = ensureWindow();
      int chunk = Math.min(windowFill - inWindow, count - filled);
      System.arraycopy(window, inWindow, bytes, filled, chunk);
      filled += chunk;
      position += chunk;
    }
    return bytes;
  }

  /** Consumes {@code count} bytes or fails when the range is truncated. */
  public void skip(long count) {
    requireAvailable(count, "skip");
    // Skipped bytes are never read: the window reloads only when a later read leaves it.
    position += count;
  }

  /**
   * Idempotently releases the page lease. A decode failure inside a try-with-resources block still
   * closes the lease; leak checks stay clean on every path.
   */
  /**
   * Feeds the bytes consumed so far, {@code [0, position())}, to {@code digest} through this
   * reader's lease. The page tail after the position never contributes. The window is reloaded on
   * the next read, so decoding may continue afterwards.
   */
  void digestConsumed(MessageDigest digest) {
    long remainingBytes = position;
    for (int pageIdx = 0; remainingBytes > 0; pageIdx++) {
      lease.readPage(pageIdx, window, 0);
      int length = (int) Math.min(remainingBytes, NativeFormat.PAGE_SIZE);
      digest.update(window, 0, length);
      remainingBytes -= length;
    }
    windowStart = -1;
    windowFill = 0;
  }

  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    lease.close();
  }

  private byte readWindowByte() {
    int inWindow = ensureWindow();
    position++;
    return window[inWindow];
  }

  /** The position's offset in the window, with the window loaded to cover it. */
  private int ensureWindow() {
    if (windowStart < 0 || position < windowStart || position - windowStart >= windowFill) {
      loadWindow();
    }
    return (int) (position - windowStart);
  }

  /** Loads up to {@link #WINDOW_PAGES} pages from the position's page with one read request. */
  private void loadWindow() {
    int indexWithinLease = (int) (position / NativeFormat.PAGE_SIZE);
    int pages =
        Math.min(window.length / NativeFormat.PAGE_SIZE, range.numPages() - indexWithinLease);
    lease.readPages(indexWithinLease, pages, window, 0);
    windowStart = (long) indexWithinLease * NativeFormat.PAGE_SIZE;
    windowFill = pages * NativeFormat.PAGE_SIZE;
  }

  private void requireAvailable(long count, String what) {
    if (count < 0) {
      throw failAt(position, "negative read length for " + what);
    }
    if (count > rangeBytes - position) {
      throw failAt(
          position,
          "truncated input: "
              + what
              + " needs "
              + count
              + " bytes but only "
              + (rangeBytes - position)
              + " remain");
    }
  }

  private void checkOffset(long streamOffset) {
    if (streamOffset < 0 || streamOffset > rangeBytes) {
      throw new IllegalArgumentException(
          "stream offset " + streamOffset + " outside the " + rangeBytes + "-byte range");
    }
  }

  private FormatException failAt(long streamOffset, String message) {
    return new FormatException(sourceLocation(streamOffset) + ": " + message);
  }

  private FormatException failAt(long streamOffset, String message, Throwable cause) {
    return new FormatException(sourceLocation(streamOffset) + ": " + message, cause);
  }
}
