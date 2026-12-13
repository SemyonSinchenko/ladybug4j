package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.CompressionType;

/**
 * The original {@code byte[]}-page, {@code long[]}-destination codec decoders, kept verbatim as the
 * permanent test oracle for the segment-to-segment production codecs. Values decode one at a time
 * into 64-bit slots exactly as the original scan path did: uncompressed and constant values
 * zero-extend from their physical width, integer bit-packing applies the frame of reference and
 * sign handling, and boolean bit-packing yields 0/1.
 */
final class ReferenceCodecs {

  /** One reference decoder. */
  interface ReferenceCodec {
    int code();

    long numValuesPerPage(int pageSize);

    void decodePage(byte[] page, int offsetInPage, int numValues, long[] dst, int dstOffset);
  }

  private ReferenceCodecs() {}

  /** Resolves the reference decoder exactly like the original {@code Codecs.open}. */
  static ReferenceCodec open(
      int compressionCode,
      int valueWidth,
      boolean signed,
      StorageMetadata.ColumnChunkMetadata metadata,
      String sourceLocation) {
    CompressionType type = Codecs.compressionType(compressionCode);
    if (type == null) {
      throw new FormatException(sourceLocation + ": unknown code " + compressionCode);
    }
    return switch (type) {
      case UNCOMPRESSED -> new Uncompressed(valueWidth, sourceLocation);
      case CONSTANT -> new Constant(valueWidth, metadata.compression().min(), sourceLocation);
      case INTEGER_BITPACKING ->
          new IntegerBitpacking(
              Codecs.bitpackInfo(
                  metadata.compression().min(), metadata.compression().max(), signed),
              valueWidth,
              sourceLocation);
      case BOOLEAN_BITPACKING -> new BooleanBitpacking(sourceLocation);
      case ALP -> throw new FormatException(sourceLocation + ": unknown code " + compressionCode);
    };
  }

  /** Reads {@code width} little-endian bytes as a two's-complement long. */
  static long readLe(byte[] bytes, int offset, int width) {
    long value = 0;
    for (int i = 0; i < width; i++) {
      value |= (bytes[offset + i] & 0xFFL) << (8 * i);
    }
    return value;
  }

  /** Copies raw little-endian values; {@code pageSize / valueWidth} values per page. */
  private static final class Uncompressed implements ReferenceCodec {
    private final int valueWidth;
    private final String sourceLocation;

    Uncompressed(int valueWidth, String sourceLocation) {
      this.valueWidth = valueWidth;
      this.sourceLocation = sourceLocation;
    }

    public int code() {
      return CompressionType.UNCOMPRESSED.nativeCode();
    }

    public long numValuesPerPage(int pageSize) {
      return pageSize / valueWidth;
    }

    public void decodePage(
        byte[] page, int offsetInPage, int numValues, long[] dst, int dstOffset) {
      long bytesNeeded = (long) numValues * valueWidth;
      long byteOffset = (long) offsetInPage * valueWidth;
      if (offsetInPage < 0 || byteOffset > page.length - bytesNeeded) {
        throw new FormatException(
            sourceLocation + ": uncompressed payload of " + bytesNeeded + " bytes leaves the page");
      }
      for (int i = 0; i < numValues; i++) {
        dst[dstOffset + i] = readLe(page, (int) (byteOffset + (long) i * valueWidth), valueWidth);
      }
    }
  }

  /** Fills the statistics minimum; constant segments occupy zero pages. */
  private static final class Constant implements ReferenceCodec {
    private final long value;
    private final String sourceLocation;

    Constant(int valueWidth, Int128 min, String sourceLocation) {
      this.value = readLe(min.toNativeBytes(), 0, valueWidth);
      this.sourceLocation = sourceLocation;
    }

    public int code() {
      return CompressionType.CONSTANT.nativeCode();
    }

    public long numValuesPerPage(int pageSize) {
      return Long.MAX_VALUE;
    }

    public void decodePage(
        byte[] page, int offsetInPage, int numValues, long[] dst, int dstOffset) {
      // The scanner calls this for zero-page segments with a null page; the constant never reads
      // it.
      for (int i = 0; i < numValues; i++) {
        dst[dstOffset + i] = value;
      }
    }
  }

  /**
   * The fastpfor layout: 32-value chunks, values packed LSB-first over little-endian fields, with
   * the frame-of-reference offset and sign handling from {@link Codecs.CodecBitpackInfo}.
   */
  private static final class IntegerBitpacking implements ReferenceCodec {
    private static final int CHUNK_SIZE = 32;
    private static final int FULL_CHUNK_BYTES = CHUNK_SIZE / 8;

    private final Codecs.CodecBitpackInfo info;
    private final int fieldBits;
    private final String sourceLocation;

    IntegerBitpacking(Codecs.CodecBitpackInfo info, int valueWidth, String sourceLocation) {
      this.info = info;
      // Physical types narrower than 32 bits pack over 8-bit fields; 4- and 8-byte types over
      // 32-bit fields (native CompressedType selection).
      this.fieldBits = valueWidth >= 4 ? 32 : 8;
      this.sourceLocation = sourceLocation;
    }

    public int code() {
      return CompressionType.INTEGER_BITPACKING.nativeCode();
    }

    public long numValuesPerPage(int pageSize) {
      if (info.bitWidth() == 0) {
        return Long.MAX_VALUE;
      }
      return (long) pageSize * 8 / info.bitWidth();
    }

    public void decodePage(
        byte[] page, int offsetInPage, int numValues, long[] dst, int dstOffset) {
      if (info.bitWidth() == 0) {
        // Zero-width packing stores no pages; the scanner never calls this, and a call would
        // only be reachable through a corrupt zero-page declaration.
        throw new FormatException(sourceLocation + ": zero-width bit-packed segment has no pages");
      }
      int bytesPerChunk = FULL_CHUNK_BYTES * info.bitWidth();
      long bitsNeeded = (long) numValues * info.bitWidth();
      if (offsetInPage < 0
          || (long) offsetInPage * info.bitWidth() > (long) page.length * 8 - bitsNeeded) {
        throw new FormatException(
            sourceLocation + ": bit-packed payload of " + bitsNeeded + " bits leaves the page");
      }
      for (int i = 0; i < numValues; i++) {
        long valuePosition = offsetInPage + i;
        int chunkIndex = (int) (valuePosition / CHUNK_SIZE);
        int posInChunk = (int) (valuePosition % CHUNK_SIZE);
        int chunkStart = chunkIndex * bytesPerChunk;
        long bitPosition = (long) posInChunk * info.bitWidth();
        int fieldIndex = (int) (bitPosition / fieldBits);
        int shift = (int) (bitPosition % fieldBits);
        long value = readField(page, chunkStart, fieldIndex, shift, info.bitWidth());
        if (info.hasNegative()) {
          value = signExtend(value, info.bitWidth());
        }
        dst[dstOffset + i] = value + info.offset();
      }
    }

    /** Reads {@code bitWidth} bits over little-endian {@code fieldBits}-sized fields. */
    private long readField(byte[] page, int chunkStart, int fieldIndex, int shift, int bitWidth) {
      int fields = (shift + bitWidth + fieldBits - 1) / fieldBits;
      long value;
      if (fieldBits == 32) {
        value = readField32(page, chunkStart + fieldIndex * 4) >>> shift;
        for (int field = 1; field < fields; field++) {
          long high = readField32(page, chunkStart + (fieldIndex + field) * 4);
          int left = field * 32 - shift;
          if (left >= 64) {
            break;
          }
          value |= high << left;
        }
      } else {
        value = (page[chunkStart + fieldIndex] & 0xFFL) >>> shift;
        for (int field = 1; field < fields; field++) {
          long high = page[chunkStart + fieldIndex + field] & 0xFFL;
          int left = field * 8 - shift;
          if (left >= 64) {
            break;
          }
          value |= high << left;
        }
      }
      long mask = bitWidth >= 64 ? -1L : (1L << bitWidth) - 1;
      return value & mask;
    }

    private static long readField32(byte[] page, int offset) {
      return page[offset] & 0xFFL
          | (page[offset + 1] & 0xFFL) << 8
          | (page[offset + 2] & 0xFFL) << 16
          | (page[offset + 3] & 0xFFL) << 24;
    }

    private static long signExtend(long value, int bitWidth) {
      if (bitWidth >= 64) {
        return value;
      }
      return (value << (64 - bitWidth)) >> (64 - bitWidth);
    }
  }

  /** One bit per value, LSB-first inside little-endian 64-bit words (native NullMask order). */
  private static final class BooleanBitpacking implements ReferenceCodec {
    private final String sourceLocation;

    BooleanBitpacking(String sourceLocation) {
      this.sourceLocation = sourceLocation;
    }

    public int code() {
      return CompressionType.BOOLEAN_BITPACKING.nativeCode();
    }

    public long numValuesPerPage(int pageSize) {
      return (long) pageSize * 8;
    }

    public void decodePage(
        byte[] page, int offsetInPage, int numValues, long[] dst, int dstOffset) {
      long bitsNeeded = (long) offsetInPage + numValues;
      if (offsetInPage < 0 || bitsNeeded > (long) page.length * 8) {
        throw new FormatException(
            sourceLocation + ": bit payload of " + numValues + " values leaves the page");
      }
      for (int i = 0; i < numValues; i++) {
        long bit = offsetInPage + i;
        int wordBase = (int) (bit >>> 6) * 8;
        int indexInWord = (int) (bit & 63);
        long word =
            (page[wordBase] & 0xFFL)
                | (page[wordBase + 1] & 0xFFL) << 8
                | (page[wordBase + 2] & 0xFFL) << 16
                | (page[wordBase + 3] & 0xFFL) << 24
                | (page[wordBase + 4] & 0xFFL) << 32
                | (page[wordBase + 5] & 0xFFL) << 40
                | (page[wordBase + 6] & 0xFFL) << 48
                | (page[wordBase + 7] & 0xFFL) << 56;
        dst[dstOffset + i] = (word >>> indexInWord) & 1L;
      }
    }
  }
}
