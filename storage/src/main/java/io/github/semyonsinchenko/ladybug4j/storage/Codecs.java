package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128;

/**
 * The version-47 codec set required by benchmark fixtures: uncompressed, constant, integer
 * bit-packing, and boolean bit-packing. Everything else fails deterministically with the segment's
 * source location before any page is read.
 *
 * <p>Wire facts verified against the pinned source and fixtures (see this change's {@code
 * native-wire-facts.md}): integer bit-packing stores 32-value chunks whose values are packed
 * LSB-first over little-endian 32-bit fields (8-bit fields for 1-byte physical types); the frame of
 * reference (offset, bit width, and sign handling) is derived from the segment statistics exactly
 * like native {@code IntegerBitpacking::getPackingInfo}; boolean bit-packing stores one bit per
 * value LSB-first inside little-endian 64-bit words ({@code NullMask} order); constant segments
 * carry their single value in the statistics minimum and occupy zero pages.
 */
public final class Codecs {

  /** Native {@code CompressionType::UNCOMPRESSED}. */
  public static final int UNCOMPRESSED = 0;

  /** Native {@code CompressionType::INTEGER_BITPACKING}. */
  public static final int INTEGER_BITPACKING = 1;

  /** Native {@code CompressionType::BOOLEAN_BITPACKING}. */
  public static final int BOOLEAN_BITPACKING = 2;

  /** Native {@code CompressionType::CONSTANT}. */
  public static final int CONSTANT = 3;

  private Codecs() {}

  /** The stable rendering used by inspection reports and diagnostics. */
  public static String name(int compressionCode) {
    return switch (compressionCode) {
      case UNCOMPRESSED -> "UNCOMPRESSED";
      case INTEGER_BITPACKING -> "INTEGER_BITPACKING";
      case BOOLEAN_BITPACKING -> "BOOLEAN_BITPACKING";
      case CONSTANT -> "CONSTANT";
      default -> "COMPRESSION<" + compressionCode + ">";
    };
  }

  /** The supported compression codes, in native numeric order. */
  public static String supportedCodes() {
    return "UNCOMPRESSED(0), INTEGER_BITPACKING(1), BOOLEAN_BITPACKING(2), CONSTANT(3)";
  }

  /** Whether {@code compressionCode} is in the supported set. */
  static boolean isSupported(int compressionCode) {
    return compressionCode == UNCOMPRESSED
        || compressionCode == CONSTANT
        || compressionCode == INTEGER_BITPACKING
        || compressionCode == BOOLEAN_BITPACKING;
  }

  /** Rejects a compression code outside the required set. */
  static void requireKnown(int compressionCode, String sourceLocation) {
    switch (compressionCode) {
      case UNCOMPRESSED, CONSTANT, INTEGER_BITPACKING, BOOLEAN_BITPACKING -> {}
      default ->
          throw new FormatException(
              sourceLocation
                  + ": compression code "
                  + compressionCode
                  + " is outside the supported set of "
                  + supportedCodes());
    }
  }

  /**
   * Prepares the codec of one segment, rejecting codes outside the required set and physical widths
   * the codec cannot decode. Called before any page read so a corrupt or unsupported declaration
   * fails before side effects.
   */
  public static Codec open(
      int compressionCode,
      int valueWidth,
      boolean signed,
      StorageMetadata.ColumnChunkMetadata metadata,
      String sourceLocation) {
    if (valueWidth <= 0 || valueWidth > 8) {
      throw new FormatException(
          sourceLocation
              + ": unsupported value width "
              + valueWidth
              + " for "
              + name(compressionCode));
    }
    return switch (compressionCode) {
      case UNCOMPRESSED -> new Uncompressed(valueWidth, sourceLocation);
      case CONSTANT -> new Constant(valueWidth, metadata.compression().min(), sourceLocation);
      case INTEGER_BITPACKING ->
          new IntegerBitpacking(
              bitpackInfo(metadata.compression().min(), metadata.compression().max(), signed),
              valueWidth,
              sourceLocation);
      case BOOLEAN_BITPACKING -> new BooleanBitpacking(sourceLocation);
      default ->
          throw new FormatException(
              sourceLocation
                  + ": compression code "
                  + compressionCode
                  + " is outside the supported set of "
                  + supportedCodes());
    };
  }

  /**
   * The frame-of-reference parameters derived from the segment statistics exactly like native
   * {@code IntegerBitpacking::getPackingInfo}: bit width, whether packed fields sign-extend, and
   * the offset added after unpacking.
   */
  public static CodecBitpackInfo bitpackInfo(Int128 min, Int128 max, boolean signed) {
    long minValue = narrow(min, signed);
    long maxValue = narrow(max, signed);
    // Statistics of a segment wider than 64 bits cannot reach this stage: the column scanner
    // rejects unsupported physical types before preparing codecs.
    if (signed) {
      boolean hasNegative;
      long offset = 0;
      int bitWidth;
      // (max - min) and (min - max) wrap like the native signed subtraction before the unsigned
      // reinterpretation, so extreme statistics behave identically.
      if (minValue > 0
          && maxValue > 0
          && bitWidthUnsigned(maxValue - minValue) < bitWidthUnsigned(maxValue)) {
        offset = minValue;
        bitWidth = bitWidthUnsigned(maxValue - minValue);
        hasNegative = false;
      } else if (minValue < 0
          && maxValue < 0
          && bitWidthUnsigned(minValue - maxValue) < bitWidthUnsigned(maxValue)) {
        offset = maxValue;
        bitWidth = bitWidthUnsigned(minValue - maxValue) + 1;
        hasNegative = true;
      } else if (minValue < 0) {
        bitWidth = bitWidthUnsigned(Math.max(unsignedAbs(minValue), unsignedAbs(maxValue))) + 1;
        hasNegative = true;
      } else {
        bitWidth = bitWidthUnsigned(Math.max(unsignedAbs(minValue), unsignedAbs(maxValue)));
        hasNegative = false;
      }
      return new CodecBitpackInfo(bitWidth, hasNegative, offset);
    }
    boolean hasNegative = false;
    long offset = 0;
    int bitWidth;
    if (Long.compareUnsigned(minValue, 0) > 0
        && Long.compareUnsigned(maxValue, 0) > 0
        && bitWidthUnsigned(maxValue - minValue) < bitWidthUnsigned(maxValue)) {
      offset = minValue;
      bitWidth = bitWidthUnsigned(maxValue - minValue);
    } else {
      bitWidth = Math.max(bitWidthUnsigned(minValue), bitWidthUnsigned(maxValue));
    }
    return new CodecBitpackInfo(bitWidth, hasNegative, offset);
  }

  /** Reads {@code width} little-endian bytes as a two's-complement long. */
  static long readLe(byte[] bytes, int offset, int width) {
    long value = 0;
    for (int i = 0; i < width; i++) {
      value |= (bytes[offset + i] & 0xFFL) << (8 * i);
    }
    return value;
  }

  /** The statistics value narrowed to its storage width, in {@code long} two's-complement form. */
  static long narrow(Int128 value, boolean signed) {
    return value.low();
  }

  /** Bits needed for one unsigned 64-bit value; zero for zero. */
  static int bitWidthUnsigned(long value) {
    return 64 - Long.numberOfLeadingZeros(value);
  }

  /** The absolute value in the unsigned domain; {@code Long.MIN_VALUE} maps to itself. */
  static long unsignedAbs(long value) {
    return Math.abs(value);
  }

  /** The derived integer-bit-packing parameters of one segment. */
  public record CodecBitpackInfo(int bitWidth, boolean hasNegative, long offset) {}

  /** Copies raw little-endian values; {@code pageSize / valueWidth} values per page. */
  private static final class Uncompressed implements Codec {
    private final int valueWidth;
    private final String sourceLocation;

    Uncompressed(int valueWidth, String sourceLocation) {
      this.valueWidth = valueWidth;
      this.sourceLocation = sourceLocation;
    }

    @Override
    public int code() {
      return UNCOMPRESSED;
    }

    @Override
    public long numValuesPerPage(int pageSize) {
      return pageSize / valueWidth;
    }

    @Override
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
  private static final class Constant implements Codec {
    private final long value;
    private final String sourceLocation;

    Constant(int valueWidth, Int128 min, String sourceLocation) {
      this.value = readLe(min.toNativeBytes(), 0, valueWidth);
      this.sourceLocation = sourceLocation;
    }

    @Override
    public int code() {
      return CONSTANT;
    }

    @Override
    public long numValuesPerPage(int pageSize) {
      return Long.MAX_VALUE;
    }

    @Override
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
   * the frame-of-reference offset and sign handling from {@link CodecBitpackInfo}.
   */
  private static final class IntegerBitpacking implements Codec {
    private static final int CHUNK_SIZE = 32;
    private static final int FULL_CHUNK_BYTES = CHUNK_SIZE / 8;

    private final CodecBitpackInfo info;
    private final int fieldBits;
    private final String sourceLocation;

    IntegerBitpacking(CodecBitpackInfo info, int valueWidth, String sourceLocation) {
      this.info = info;
      // Physical types narrower than 32 bits pack over 8-bit fields; 4- and 8-byte types over
      // 32-bit fields (native CompressedType selection).
      this.fieldBits = valueWidth >= 4 ? 32 : 8;
      this.sourceLocation = sourceLocation;
    }

    @Override
    public int code() {
      return INTEGER_BITPACKING;
    }

    @Override
    public long numValuesPerPage(int pageSize) {
      if (info.bitWidth() == 0) {
        return Long.MAX_VALUE;
      }
      return (long) pageSize * 8 / info.bitWidth();
    }

    @Override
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
  private static final class BooleanBitpacking implements Codec {
    private final String sourceLocation;

    BooleanBitpacking(String sourceLocation) {
      this.sourceLocation = sourceLocation;
    }

    @Override
    public int code() {
      return BOOLEAN_BITPACKING;
    }

    @Override
    public long numValuesPerPage(int pageSize) {
      return (long) pageSize * 8;
    }

    @Override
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
