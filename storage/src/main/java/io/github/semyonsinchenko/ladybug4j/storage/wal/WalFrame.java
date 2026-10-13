package io.github.semyonsinchenko.ladybug4j.storage.wal;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import java.util.Optional;

/**
 * One validated record frame: the unsigned 64-bit length prefix, exactly that many body bytes
 * starting with the one-byte record type, and - when the WAL enables checksums - one stored
 * checksum word covering the length prefix plus the body. All offsets are absolute artifact
 * offsets; {@code endOffset} includes the checksum word when present.
 *
 * <p>Lifetime: immutable metadata over the inspected read-only artifact ({@code IMMUTABLE_PLAN}); a
 * frame owns no buffer, channel, or lease.
 */
public record WalFrame(
    long startOffset,
    long endOffset,
    long payloadStart,
    long payloadEnd,
    int typeCode,
    boolean checksummed,
    boolean checksumValid) {

  /** The frame length including the prefix and any checksum word. */
  public long framedLength() {
    return endOffset - startOffset;
  }

  /** The declared body length (the length-prefix value). */
  public long payloadLength() {
    return payloadEnd - payloadStart;
  }

  /** The record type for {@link #typeCode}, or empty when v0.21.1 does not define the code. */
  public Optional<WalRecordType> type() {
    return WalRecordType.ofCode(typeCode);
  }

  /**
   * Bounded forward cursor over record frames of one WAL object stream. Every step performs the
   * checked length arithmetic and - when checksums are enabled - the full object checksum before
   * the frame is handed out, so a returned frame is physically valid. The cursor stops at the first
   * untrusted boundary with a {@link ScanStop}; it never resynchronizes into later bytes and holds
   * at most one reusable chunk buffer ({@code BATCH_LOCAL}).
   */
  public static final class Cursor {

    /** Why the cursor stopped; each kind is pinned to the v0.21.1 frame grammar. */
    public enum StopKind {
      /** The file ends inside the header content or its checksum. */
      TRUNCATED_HEADER,
      /** EOF cuts a frame whose declared length fits the file (a torn tail). */
      TRUNCATED_FRAME,
      /** EOF cuts the checksum word of a complete body. */
      TRUNCATED_CHECKSUM,
      /** The length prefix overflows the frame arithmetic (no torn write can produce it). */
      IMPOSSIBLE_RECORD_LENGTH,
      /** The stored checksum word differs from the covered bytes. */
      CHECKSUM_MISMATCH,
      /** The frame body is too short to carry a record type. */
      EMPTY_BODY,
      /** The body's record type is not defined by v0.21.1. */
      UNKNOWN_RECORD_TYPE
    }

    /** One stopped scan: why it stopped, where, and how many bytes remain available. */
    public record ScanStop(StopKind kind, long offset, long availableExtent, String detail) {}

    private static final int CHUNK_BYTES = 64 * 1024;
    private static final int WORD_BYTES = 8;

    private final WalInput input;
    private final boolean checksummed;
    private final long headerWidth;
    private final long sizeBytes;
    private final byte[] chunk = new byte[CHUNK_BYTES];
    private long nextOffset;
    private ScanStop stop;

    private Cursor(WalInput input, long firstFrameOffset, boolean checksummed) {
      this.input = input;
      this.checksummed = checksummed;
      this.headerWidth = firstFrameOffset;
      this.sizeBytes = input.sizeBytes();
      this.nextOffset = firstFrameOffset;
    }

    /** Opens the frame stream positioned after the header object. */
    public static Cursor afterHeader(WalInput input, WalHeader header) {
      return new Cursor(
          input, WalHeader.width(header.checksumsEnabled()), header.checksumsEnabled());
    }

    /** The offset of the next {@link #next} call. */
    public long nextOffset() {
      return nextOffset;
    }

    /** Why the last {@link #next} returned null, or empty at a clean end of stream. */
    public Optional<ScanStop> stop() {
      return Optional.ofNullable(stop);
    }

    /**
     * The next frame, or null at the end of the stream. Every returned frame passed the length,
     * type, and (when enabled) checksum verification, with exactly one exception: a frame whose
     * stored checksum mismatches is returned once with {@code checksumValid = false} and the
     * recorded stop, and the cursor never advances past it. A clean end means the snapshotted size
     * was reached exactly; any other end records a {@link ScanStop} first.
     */
    public WalFrame next() {
      if (stop != null) {
        throw new FormatException("frame cursor already stopped: " + stop.detail());
      }
      if (nextOffset == sizeBytes) {
        return null;
      }
      if (nextOffset > sizeBytes) {
        throw new FormatException("frame cursor moved past the snapshotted size");
      }
      if (sizeBytes - nextOffset < WORD_BYTES) {
        return truncatedPrefix();
      }
      long length = readLengthPrefix();
      long payloadStart;
      long checksumStart;
      long end;
      try {
        if (length < 0) {
          throw new ArithmeticException("unsigned length exceeds Long.MAX_VALUE");
        }
        payloadStart = Math.addExact(nextOffset, WORD_BYTES);
        checksumStart = Math.addExact(payloadStart, length);
        end = Math.addExact(checksumStart, checksummed ? WalHeader.CHECKSUM_WORD_BYTES : 0);
      } catch (ArithmeticException overflow) {
        stop =
            new ScanStop(
                StopKind.IMPOSSIBLE_RECORD_LENGTH,
                nextOffset,
                sizeBytes - nextOffset,
                "declared record length "
                    + Long.toUnsignedString(length)
                    + " overflows the frame arithmetic");
        return null;
      }
      if (end > sizeBytes) {
        stop =
            new ScanStop(
                checksummed && checksumStart <= sizeBytes && sizeBytes < end
                    ? StopKind.TRUNCATED_CHECKSUM
                    : StopKind.TRUNCATED_FRAME,
                nextOffset,
                sizeBytes - nextOffset,
                "file ends "
                    + (sizeBytes - nextOffset)
                    + " bytes into a frame declaring "
                    + Long.toUnsignedString(length)
                    + " body bytes");
        return null;
      }
      if (length == 0) {
        stop =
            new ScanStop(
                StopKind.EMPTY_BODY,
                nextOffset,
                sizeBytes - nextOffset,
                "record frame declares an empty body without a record type");
        return null;
      }
      int typeCode = readU8(payloadStart);
      boolean checksumValid = !checksummed || verifyChecksum(nextOffset, checksumStart);
      WalFrame frame =
          new WalFrame(
              nextOffset, end, payloadStart, checksumStart, typeCode, checksummed, checksumValid);
      if (checksummed && !checksumValid) {
        // Physical validity precedes semantic type dispatch. The object is named but never trusted,
        // and an unknown type byte inside a checksum-failed object is not interpreted.
        stop =
            new ScanStop(
                StopKind.CHECKSUM_MISMATCH,
                nextOffset,
                sizeBytes - nextOffset,
                "stored checksum does not cover the frame bytes");
        return frame;
      }
      if (WalRecordType.ofCode(typeCode).isEmpty()) {
        // The frame's envelope - including its checksum - is valid; it is returned once so
        // callers can name the offending type, and the cursor never advances past it.
        stop =
            new ScanStop(
                StopKind.UNKNOWN_RECORD_TYPE,
                nextOffset,
                sizeBytes - nextOffset,
                "record type code " + typeCode + " is not defined by v0.21.1");
        return frame;
      }
      nextOffset = end;
      return frame;
    }

    private long readLengthPrefix() {
      byte[] prefix = new byte[WORD_BYTES];
      input.read(nextOffset, prefix, 0, WORD_BYTES);
      long length = 0;
      for (int i = WORD_BYTES - 1; i >= 0; i--) {
        length = (length << 8) | (prefix[i] & 0xFFL);
      }
      return length;
    }

    private int readU8(long offset) {
      byte[] one = new byte[1];
      input.read(offset, one, 0, 1);
      return one[0] & 0xFF;
    }

    /** Streams the covered range through the pinned checksum and compares the stored word. */
    private boolean verifyChecksum(long objectStart, long storedOffset) {
      WalChecksum checksum = new WalChecksum();
      long position = objectStart;
      while (position < storedOffset) {
        int take = (int) Math.min((long) CHUNK_BYTES, storedOffset - position);
        input.read(position, chunk, 0, take);
        checksum.update(chunk, 0, take);
        position += take;
      }
      byte[] stored = new byte[WalHeader.CHECKSUM_WORD_BYTES];
      input.read(storedOffset, stored, 0, WalHeader.CHECKSUM_WORD_BYTES);
      long expected = 0;
      for (int i = WalHeader.CHECKSUM_WORD_BYTES - 1; i >= 0; i--) {
        expected = (expected << 8) | (stored[i] & 0xFFL);
      }
      return checksum.value() == expected;
    }

    private WalFrame truncatedPrefix() {
      long remaining = sizeBytes - nextOffset;
      boolean insideHeader = nextOffset < headerWidth;
      stop =
          new ScanStop(
              insideHeader ? StopKind.TRUNCATED_HEADER : StopKind.TRUNCATED_FRAME,
              nextOffset,
              remaining,
              insideHeader
                  ? "file ends after " + remaining + " of " + headerWidth + " header bytes"
                  : "trailing " + remaining + " byte(s) cannot hold a record length prefix");
      return null;
    }
  }
}
