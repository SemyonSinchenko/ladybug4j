package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.CodecSupport;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.CompressionType;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.Int128Math;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.Validity;
import io.github.semyonsinchenko.ladybug4j.storage.model.PageRange;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * The version-49 codec set: uncompressed, constant, integer bit-packing, boolean bit-packing, and
 * ALP for floating columns. Everything else fails deterministically with the segment's source
 * location before any page is read.
 *
 * <p>Wire facts verified against the pinned source and fixtures (see {@code
 * fixtures/native-v49/provenance/node-columns-wire-facts.md}): integer bit-packing stores 32-value
 * chunks whose values are packed LSB-first over little-endian 32-bit fields (8-bit fields for
 * 1-byte physical types); the frame of reference (offset, bit width, and sign handling) is derived
 * from the segment statistics exactly like native {@code IntegerBitpacking::getPackingInfo};
 * boolean bit-packing stores one bit per value LSB-first inside little-endian 64-bit words ({@code
 * NullMask} order); constant segments carry their single value in the statistics minimum and occupy
 * zero pages. Floating columns open through {@link #openFloating}; see {@link Alp} and {@code
 * fixtures/native-v49/provenance/floating-native-facts.md}.
 */
public final class Codecs {

  /** The compression table rows indexed by native code; {@code null} where native has none. */
  private static final CompressionType[] BY_CODE = byCode();

  private static final String SUPPORTED_CODES = supportedCodeList();

  private Codecs() {}

  /** The stable rendering used by inspection reports and diagnostics. */
  public static String name(int compressionCode) {
    CompressionType type = compressionType(compressionCode);
    return type == null ? "COMPRESSION<" + compressionCode + ">" : type.name();
  }

  /** The compression table row of a native code, or {@code null} for a code native lacks. */
  public static CompressionType compressionType(int compressionCode) {
    return compressionCode >= 0 && compressionCode < BY_CODE.length
        ? BY_CODE[compressionCode]
        : null;
  }

  /** The supported compression codes, in native numeric order. */
  public static String supportedCodes() {
    return SUPPORTED_CODES;
  }

  /** Whether {@code compressionCode} is in the supported set. */
  static boolean isSupported(int compressionCode) {
    CompressionType type = compressionType(compressionCode);
    return type != null && type.support() == CodecSupport.DECODED;
  }

  /** Rejects a compression code outside the required set. */
  static void requireKnown(int compressionCode, String sourceLocation) {
    if (!isSupported(compressionCode)) {
      throw outsideSupportedSet(compressionCode, sourceLocation);
    }
  }

  private static FormatException outsideSupportedSet(int compressionCode, String sourceLocation) {
    return new FormatException(
        sourceLocation
            + ": compression code "
            + compressionCode
            + " is outside the supported set of "
            + supportedCodes());
  }

  private static CompressionType[] byCode() {
    int maxCode = 0;
    for (CompressionType type : CompressionType.values()) {
      maxCode = Math.max(maxCode, type.nativeCode());
    }
    CompressionType[] byCode = new CompressionType[maxCode + 1];
    for (CompressionType type : CompressionType.values()) {
      byCode[type.nativeCode()] = type;
    }
    return byCode;
  }

  private static String supportedCodeList() {
    StringBuilder codes = new StringBuilder();
    for (CompressionType type : CompressionType.values()) {
      if (type.support() == CodecSupport.DECODED) {
        if (!codes.isEmpty()) {
          codes.append(", ");
        }
        codes.append(type.name()).append('(').append(type.nativeCode()).append(')');
      }
    }
    return codes.toString();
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
    CompressionType type = compressionType(compressionCode);
    if (type == null) {
      throw outsideSupportedSet(compressionCode, sourceLocation);
    }
    return switch (type) {
      case UNCOMPRESSED -> new Uncompressed(valueWidth, sourceLocation);
      case CONSTANT -> new Constant(valueWidth, metadata.compression().min(), sourceLocation);
      case INTEGER_BITPACKING ->
          new IntegerBitpacking(
              bitpackInfo(metadata.compression().min(), metadata.compression().max(), signed),
              valueWidth,
              signed,
              sourceLocation);
      case BOOLEAN_BITPACKING -> new BooleanBitpacking(sourceLocation);
      case ALP ->
          throw new FormatException(
              sourceLocation + ": ALP segment in a column that is not FLOAT or DOUBLE");
    };
  }

  /**
   * Prepares the codec of one {@code FLOAT} ({@code valueWidth} 4) or {@code DOUBLE} (8) segment.
   * Native writes floating segments as {@code UNCOMPRESSED}, {@code CONSTANT} or {@code ALP} only
   * ({@code GetFloatCompressionMetadata}); a bit-packed declaration is rejected, and ALP metadata
   * is validated against native's tables and the segment's page range, all before any page read.
   */
  public static Codec openFloating(
      int compressionCode,
      int valueWidth,
      StorageMetadata.ColumnChunkMetadata metadata,
      String sourceLocation) {
    if (valueWidth != 4 && valueWidth != 8) {
      throw new FormatException(
          sourceLocation + ": unsupported floating value width " + valueWidth);
    }
    CompressionType type = compressionType(compressionCode);
    if (type == null) {
      throw outsideSupportedSet(compressionCode, sourceLocation);
    }
    return switch (type) {
      case UNCOMPRESSED -> new Uncompressed(valueWidth, sourceLocation);
      case CONSTANT -> new Constant(floatingConstant(metadata.compression().min(), valueWidth));
      case ALP -> Alp.open(valueWidth, metadata, sourceLocation);
      case INTEGER_BITPACKING, BOOLEAN_BITPACKING ->
          throw new FormatException(
              sourceLocation
                  + ": "
                  + type.name()
                  + " is not a floating codec; native writes UNCOMPRESSED, CONSTANT or ALP");
    };
  }

  /**
   * Prepares the codec of one 16-byte segment: {@code INT128}, an {@code INT128}-backed {@code
   * DECIMAL} ({@code signed}) or {@code UINT128}. Native writes {@code UINT128} uncompressed only
   * and fills its statistics with placeholders, so any other {@code UINT128} codec is rejected and
   * its statistics are never read. A signed segment may also be {@code CONSTANT} or {@code
   * INTEGER_BITPACKING}; a packed width of 128 bits, which native stores uncompressed instead, is
   * rejected. Every check runs before any page read.
   */
  public static Codec openWide(
      int compressionCode,
      boolean signed,
      StorageMetadata.ColumnChunkMetadata metadata,
      String sourceLocation) {
    CompressionType type = compressionType(compressionCode);
    if (type == null) {
      throw outsideSupportedSet(compressionCode, sourceLocation);
    }
    if (!signed && type != CompressionType.UNCOMPRESSED) {
      throw new FormatException(
          sourceLocation
              + ": "
              + type.name()
              + " UINT128 segment; native writes UNCOMPRESSED only");
    }
    return switch (type) {
      case UNCOMPRESSED -> new Uncompressed(WIDE_WIDTH, sourceLocation);
      case CONSTANT -> new WideConstant(metadata.compression().min());
      case INTEGER_BITPACKING ->
          new WideBitpacking(
              wideBitpackInfo(metadata.compression().min(), metadata.compression().max()),
              sourceLocation);
      case BOOLEAN_BITPACKING, ALP ->
          throw new FormatException(
              sourceLocation + ": " + type.name() + " is not a codec of a 16-byte column");
    };
  }

  /**
   * Prepares the codec of one {@code INTERVAL} segment. Native writes value-bearing segments
   * uncompressed at 16 bytes, and an empty nested child chunk as {@code CONSTANT} with zero values
   * and zero pages (column_chunk_data.cpp:360, column_chunk_metadata.cpp:62); the statistics of
   * either are placeholders and are never read. Anything else is refused with {@code support}'s
   * stable diagnostic before any page read.
   *
   * @throws UnsupportedFeatureException for another codec or a {@code CONSTANT} segment that
   *     declares values or pages
   */
  static Codec openInterval(
      int compressionCode,
      StorageMetadata.ColumnChunkMetadata metadata,
      SupportEntry support,
      String sourceLocation) {
    if (compressionCode == CompressionType.UNCOMPRESSED.nativeCode()) {
      return new Uncompressed(WIDE_WIDTH, sourceLocation);
    }
    PageRange range = metadata.pageRange();
    if (compressionCode == CompressionType.CONSTANT.nativeCode()
        && metadata.numValues() == 0
        && (range.isAbsent() || range.numPages() == 0)) {
      return new WideConstant(metadata.compression().min());
    }
    throw new UnsupportedFeatureException(
        support,
        sourceLocation
            + ": INTERVAL segment uses "
            + name(compressionCode)
            + " with "
            + metadata.numValues()
            + " values; native writes UNCOMPRESSED, or CONSTANT for an empty chunk");
  }

  /** The value width of 16-byte bodies. */
  static final int WIDE_WIDTH = 16;

  /**
   * The value bits of a constant floating segment. Native stores a floating minimum as a {@code
   * double} ({@code StorageValue}) and decodes a constant {@code FLOAT} segment as {@code (float)}
   * of it (compression.cpp).
   */
  static long floatingConstant(Int128 min, int valueWidth) {
    long doubleBits = min.low();
    return valueWidth == 8
        ? doubleBits
        : Float.floatToRawIntBits((float) Double.longBitsToDouble(doubleBits)) & 0xFFFFFFFFL;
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

  /**
   * Native {@code IntegerBitpacking<int128_t>::getPackingInfo} over the 16-byte statistics: a frame
   * of reference only when both bounds are positive (or both negative) and it saves a bit, else a
   * width covering the larger magnitude plus a sign bit when the minimum is negative. A minimum of
   * {@code INT128_MIN} or a width of 128 is the full-width layout that native stores {@code
   * UNCOMPRESSED}; it is returned with width 128, which {@link WideBitpacking} rejects.
   */
  public static WideBitpackInfo wideBitpackInfo(Int128 min, Int128 max) {
    long minLow = min.low();
    long minHigh = min.high();
    long maxLow = max.low();
    long maxHigh = max.high();
    if (minHigh == Long.MIN_VALUE && minLow == 0) {
      return new WideBitpackInfo(128, false, 0, 0);
    }
    boolean minPositive = Int128Math.compare(minLow, minHigh, 0, 0) > 0;
    boolean maxPositive = Int128Math.compare(maxLow, maxHigh, 0, 0) > 0;
    int maxBits = bitWidth128(maxLow, maxHigh);
    if (minPositive && maxPositive) {
      long rangeLow = Int128Math.subtractLow(maxLow, minLow);
      long rangeHigh = Int128Math.subtractHigh(maxLow, maxHigh, minLow, minHigh);
      int rangeBits = bitWidth128(rangeLow, rangeHigh);
      if (rangeBits < maxBits) {
        return new WideBitpackInfo(rangeBits, false, minLow, minHigh);
      }
    }
    boolean minNegative = minHigh < 0;
    if (minNegative && maxHigh < 0) {
      // Unreachable for min < max, as native: (U)(min - max) is never small. Kept as a port.
      long rangeLow = Int128Math.subtractLow(minLow, maxLow);
      long rangeHigh = Int128Math.subtractHigh(minLow, minHigh, maxLow, maxHigh);
      int rangeBits = bitWidth128(rangeLow, rangeHigh);
      if (rangeBits < maxBits) {
        return checkedWide(new WideBitpackInfo(rangeBits + 1, true, maxLow, maxHigh));
      }
    }
    long absMinLow = minNegative ? Int128Math.negateLow(minLow) : minLow;
    long absMinHigh = minNegative ? Int128Math.negateHigh(minLow, minHigh) : minHigh;
    long absMaxLow = maxHigh < 0 ? Int128Math.negateLow(maxLow) : maxLow;
    long absMaxHigh = maxHigh < 0 ? Int128Math.negateHigh(maxLow, maxHigh) : maxHigh;
    boolean minLarger =
        Int128Math.compareUnsigned(absMinLow, absMinHigh, absMaxLow, absMaxHigh) > 0;
    int bits = minLarger ? bitWidth128(absMinLow, absMinHigh) : bitWidth128(absMaxLow, absMaxHigh);
    return checkedWide(new WideBitpackInfo(minNegative ? bits + 1 : bits, minNegative, 0, 0));
  }

  private static WideBitpackInfo checkedWide(WideBitpackInfo info) {
    return info.bitWidth() >= 128 ? new WideBitpackInfo(128, false, 0, 0) : info;
  }

  /** Bits needed for one unsigned 128-bit value; zero for zero. */
  static int bitWidth128(long low, long high) {
    return high != 0 ? 128 - Long.numberOfLeadingZeros(high) : bitWidthUnsigned(low);
  }

  /** The derived integer-bit-packing parameters of one 16-byte segment. */
  public record WideBitpackInfo(
      int bitWidth, boolean hasNegative, long offsetLow, long offsetHigh) {}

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

  /** Stores the low {@code width} bytes of {@code value} little-endian at {@code offset}. */
  static void store(MemorySegment dst, long offset, int width, long value) {
    switch (width) {
      case 8 -> dst.set(NativeLayouts.LE_LONG, offset, value);
      case 4 -> dst.set(NativeLayouts.LE_INT, offset, (int) value);
      case 2 -> dst.set(NativeLayouts.LE_SHORT, offset, (short) value);
      case 1 -> dst.set(ValueLayout.JAVA_BYTE, offset, (byte) value);
      default -> throw new IllegalArgumentException("unsupported destination width " + width);
    }
  }

  /** Loads a {@code width}-byte little-endian value at {@code offset}, zero-extended. */
  static long loadUnsigned(MemorySegment src, long offset, int width) {
    return switch (width) {
      case 8 -> src.get(NativeLayouts.LE_LONG, offset);
      case 4 -> src.get(NativeLayouts.LE_INT, offset) & 0xFFFFFFFFL;
      case 2 -> src.get(NativeLayouts.LE_SHORT, offset) & 0xFFFFL;
      case 1 -> src.get(ValueLayout.JAVA_BYTE, offset) & 0xFFL;
      default -> {
        long value = 0;
        for (int i = 0; i < width; i++) {
          value |= (src.get(ValueLayout.JAVA_BYTE, offset + i) & 0xFFL) << (8 * i);
        }
        yield value;
      }
    };
  }

  /**
   * The largest in-page value offset of gather slots {@code [from, from + count)}, rejecting a
   * negative offset or one outside the {@code int} page domain before any value is decoded.
   */
  private static int largestGatherOffset(
      MemorySegment positions, int from, int count, String sourceLocation) {
    long largest = 0;
    long smallest = 0;
    long end = (long) (from + count) * 8;
    for (long at = (long) from * 8; at < end; at += 8) {
      long position = positions.get(NativeLayouts.LE_LONG, at);
      largest = Math.max(largest, position);
      smallest = Math.min(smallest, position);
    }
    if (smallest < 0 || largest > Integer.MAX_VALUE) {
      throw new FormatException(
          sourceLocation
              + ": gathered value offset "
              + (smallest < 0 ? smallest : largest)
              + " leaves the page");
    }
    return (int) largest;
  }

  /** Writes one 0/1 bit per nonzero/zero value, inverted on request; returns any set source bit. */
  private static boolean storeBit(MemorySegment dst, long bit, boolean set, boolean invert) {
    if (set != invert) {
      Validity.setValid(dst, bit);
    } else {
      Validity.setNull(dst, bit);
    }
    return set;
  }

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
      return CompressionType.UNCOMPRESSED.nativeCode();
    }

    @Override
    public long numValuesPerPage(int pageSize) {
      return pageSize / valueWidth;
    }

    private long checkedByteOffset(MemorySegment page, int offsetInPage, int count) {
      long bytesNeeded = (long) count * valueWidth;
      long byteOffset = (long) offsetInPage * valueWidth;
      if (offsetInPage < 0 || count < 0 || byteOffset > page.byteSize() - bytesNeeded) {
        throw new FormatException(
            sourceLocation + ": uncompressed payload of " + bytesNeeded + " bytes leaves the page");
      }
      return byteOffset;
    }

    @Override
    public void decode(
        MemorySegment page,
        int offsetInPage,
        int count,
        MemorySegment dst,
        long dstByteOffset,
        int dstWidth) {
      long byteOffset = checkedByteOffset(page, offsetInPage, count);
      if (dstWidth == valueWidth) {
        MemorySegment.copy(page, byteOffset, dst, dstByteOffset, (long) count * valueWidth);
        return;
      }
      for (int i = 0; i < count; i++) {
        store(
            dst,
            dstByteOffset + (long) i * dstWidth,
            dstWidth,
            loadUnsigned(page, byteOffset + (long) i * valueWidth, valueWidth));
      }
    }

    @Override
    public long decodeOne(MemorySegment page, int offsetInPage) {
      return loadUnsigned(page, checkedByteOffset(page, offsetInPage, 1), valueWidth);
    }

    @Override
    public void gather(
        MemorySegment page,
        MemorySegment positions,
        int from,
        int count,
        MemorySegment dst,
        long dstByteOffset) {
      if (count == 0) {
        return;
      }
      checkedByteOffset(page, largestGatherOffset(positions, from, count, sourceLocation), 1);
      for (int i = 0; i < count; i++) {
        long position = positions.get(NativeLayouts.LE_LONG, (long) (from + i) * 8);
        dst.set(
            NativeLayouts.LE_LONG,
            dstByteOffset + (long) i * 8,
            loadUnsigned(page, position * valueWidth, valueWidth));
      }
    }

    @Override
    public boolean decodeBits(
        MemorySegment page,
        int offsetInPage,
        int count,
        MemorySegment dst,
        long dstBit,
        boolean invert) {
      long byteOffset = checkedByteOffset(page, offsetInPage, count);
      boolean anySet = false;
      for (int i = 0; i < count; i++) {
        long value = loadUnsigned(page, byteOffset + (long) i * valueWidth, valueWidth);
        anySet |= storeBit(dst, dstBit + i, value != 0, invert);
      }
      return invert && anySet;
    }
  }

  /** Fills the statistics minimum; constant segments occupy zero pages. */
  private static final class Constant implements Codec {
    private final long value;

    Constant(int valueWidth, Int128 min, String sourceLocation) {
      this(readLe(min.toNativeBytes(), 0, valueWidth));
    }

    Constant(long value) {
      this.value = value;
    }

    @Override
    public int code() {
      return CompressionType.CONSTANT.nativeCode();
    }

    @Override
    public long numValuesPerPage(int pageSize) {
      return Long.MAX_VALUE;
    }

    @Override
    public void decode(
        MemorySegment page,
        int offsetInPage,
        int count,
        MemorySegment dst,
        long dstByteOffset,
        int dstWidth) {
      // Zero-page segments: the page argument is null and never read.
      long end = dstByteOffset + (long) count * dstWidth;
      switch (dstWidth) {
        case 8 -> {
          for (long at = dstByteOffset; at < end; at += 8) {
            dst.set(NativeLayouts.LE_LONG, at, value);
          }
        }
        case 4 -> {
          for (long at = dstByteOffset; at < end; at += 4) {
            dst.set(NativeLayouts.LE_INT, at, (int) value);
          }
        }
        default -> {
          for (long at = dstByteOffset; at < end; at += dstWidth) {
            store(dst, at, dstWidth, value);
          }
        }
      }
    }

    @Override
    public long decodeOne(MemorySegment page, int offsetInPage) {
      return value;
    }

    @Override
    public void gather(
        MemorySegment page,
        MemorySegment positions,
        int from,
        int count,
        MemorySegment dst,
        long dstByteOffset) {
      // Zero-page segments: every position holds the same value.
      long end = dstByteOffset + (long) count * 8;
      for (long at = dstByteOffset; at < end; at += 8) {
        dst.set(NativeLayouts.LE_LONG, at, value);
      }
    }

    @Override
    public boolean decodeBits(
        MemorySegment page,
        int offsetInPage,
        int count,
        MemorySegment dst,
        long dstBit,
        boolean invert) {
      boolean set = value != 0;
      Validity.fillRange(dst, dstBit, dstBit + count, set != invert);
      return invert && set && count > 0;
    }
  }

  /**
   * The fastpfor layout: 32-value chunks of {@code 32 * bitWidth} bits whose values are packed
   * LSB-first over little-endian fields. Because every chunk is exactly {@code 32 * bitWidth} bits
   * and the fields are little-endian, a page is one LSB-first bit stream in which value {@code v}
   * occupies bits {@code [v * bitWidth, (v + 1) * bitWidth)}; the decoder walks that stream with
   * 64-bit little-endian loads and applies the frame of reference from {@link CodecBitpackInfo}.
   * Whole 32-value chunks decoded into 8-byte slots, or into 4-byte slots at widths up to 32, use
   * the build-time generated {@code BlockUnpack} routines and then apply the frame of reference in
   * one tight loop; page edges keep the per-value path.
   */
  private static final class IntegerBitpacking implements Codec {

    /** Fewest whole 32-value chunks of a run that take the staged path. */
    private static final int STAGED_MIN_CHUNKS = 2;

    private final int bitWidth;
    private final boolean hasNegative;
    private final long offset;
    private final long mask;
    private final boolean signed;
    private final int widthShift;
    // Values per native page, kept because span decoding asks once per window and the division by
    // the bit width showed in profiles; an int fits the object's padding, a long would not.
    private final int valuesPerNativePage;
    private final String sourceLocation;

    IntegerBitpacking(
        CodecBitpackInfo info, int valueWidth, boolean signed, String sourceLocation) {
      this.bitWidth = info.bitWidth();
      this.hasNegative = info.hasNegative();
      this.offset = info.offset();
      this.mask = bitWidth >= 64 ? -1L : (1L << bitWidth) - 1;
      this.signed = signed;
      this.widthShift = 64 - valueWidth * 8;
      this.valuesPerNativePage = bitWidth == 0 ? 0 : NativeFormat.PAGE_SIZE * 8 / bitWidth;
      this.sourceLocation = sourceLocation;
    }

    @Override
    public int code() {
      return CompressionType.INTEGER_BITPACKING.nativeCode();
    }

    @Override
    public long numValuesPerPage(int pageSize) {
      if (bitWidth == 0) {
        return Long.MAX_VALUE;
      }
      if (pageSize == NativeFormat.PAGE_SIZE) {
        return valuesPerNativePage;
      }
      return (long) pageSize * 8 / bitWidth;
    }

    /** One fastpfor chunk: 32 values unpack through a generated block routine. */
    @Override
    public int blockValues() {
      return 32;
    }

    private long checkedFirstBit(MemorySegment page, int offsetInPage, int count) {
      if (bitWidth == 0) {
        // Native v0.22.1 chooses CONSTANT whenever every value of a chunk is byte-identical
        // (compression.cpp, ConstantCompression::analyze), so it never writes a zero-width
        // bit-packed body; one is a corrupt declaration and fails here.
        throw new FormatException(sourceLocation + ": zero-width bit-packed segment has no pages");
      }
      long bitsNeeded = (long) count * bitWidth;
      if (offsetInPage < 0
          || count < 0
          || (long) offsetInPage * bitWidth > page.byteSize() * 8 - bitsNeeded) {
        throw new FormatException(
            sourceLocation + ": bit-packed payload of " + bitsNeeded + " bits leaves the page");
      }
      return (long) offsetInPage * bitWidth;
    }

    @Override
    public void decode(
        MemorySegment page,
        int offsetInPage,
        int count,
        MemorySegment dst,
        long dstByteOffset,
        int dstWidth) {
      decode(page, offsetInPage, count, dst, dstByteOffset, dstWidth, null);
    }

    @Override
    public void decode(
        MemorySegment page,
        int offsetInPage,
        int count,
        MemorySegment dst,
        long dstByteOffset,
        int dstWidth,
        UnpackScratch scratch) {
      long bit = checkedFirstBit(page, offsetInPage, count);
      // Staging through heap words drops the per-access segment checks of the block routines
      // but pays two bulk copies per call: it wins from two whole chunks at the widths that have
      // a word routine and loses on one chunk (kernel decision record "Bit-unpack staged through
      // heap words").
      if (scratch != null
          && BlockUnpack.hasWords(bitWidth)
          && (dstWidth == 8 || (dstWidth == 4 && bitWidth <= 32))) {
        int head = Math.min(count, (32 - (offsetInPage & 31)) & 31);
        int chunks = (count - head) >>> 5;
        if (chunks >= STAGED_MIN_CHUNKS) {
          decodeValues(page, bit, head, dst, dstByteOffset, dstWidth);
          long chunkByte = ((long) (offsetInPage + head) * bitWidth) >>> 3;
          decodeStaged(
              page,
              chunkByte,
              chunks,
              dst,
              dstByteOffset + (long) head * dstWidth,
              dstWidth,
              scratch);
          int done = head + (chunks << 5);
          decodeValues(
              page,
              bit + (long) done * bitWidth,
              count - done,
              dst,
              dstByteOffset + (long) done * dstWidth,
              dstWidth);
          return;
        }
      }
      if (dstWidth == 8 || (dstWidth == 4 && bitWidth <= 32)) {
        // Whole 32-value chunks go through the generated block routines; the values before the
        // first chunk boundary and after the last one take the per-value path.
        int head = Math.min(count, (32 - (offsetInPage & 31)) & 31);
        int chunks = (count - head) >>> 5;
        if (chunks > 0) {
          decodeValues(page, bit, head, dst, dstByteOffset, dstWidth);
          long at = dstByteOffset + (long) head * dstWidth;
          long chunk = ((long) (offsetInPage + head) * bitWidth) >>> 3;
          long chunkBytes = 4L * bitWidth;
          for (int c = 0; c < chunks; c++, chunk += chunkBytes, at += 32L * dstWidth) {
            BlockUnpack.unpack(bitWidth, page, chunk, dst, at, dstWidth);
          }
          finishInPlace(dst, dstByteOffset + (long) head * dstWidth, chunks << 5, dstWidth);
          int done = head + (chunks << 5);
          decodeValues(
              page,
              bit + (long) done * bitWidth,
              count - done,
              dst,
              dstByteOffset + (long) done * dstWidth,
              dstWidth);
          return;
        }
      }
      decodeValues(page, bit, count, dst, dstByteOffset, dstWidth);
    }

    /**
     * Decodes {@code chunks} whole 32-value chunks starting at page byte {@code chunkByte} through
     * {@code scratch}, at most {@link UnpackScratch#CHUNKS} at a time: one bounded copy of their
     * words out of the page, the generated heap-word routines, {@link #finish} in the heap, and one
     * bounded copy into {@code dst}. The caller has checked that the chunks lie in the page.
     */
    private void decodeStaged(
        MemorySegment page,
        long chunkByte,
        int chunks,
        MemorySegment dst,
        long dstByteOffset,
        int dstWidth,
        UnpackScratch scratch) {
      int[] words = scratch.words;
      long[] values = scratch.values;
      long at = dstByteOffset;
      int remaining = chunks;
      while (remaining > 0) {
        int staged = Math.min(remaining, UnpackScratch.CHUNKS);
        int wordCount = staged * bitWidth;
        MemorySegment.copy(page, NativeLayouts.LE_INT, chunkByte, words, 0, wordCount);
        for (int chunk = 0; chunk < staged; chunk++) {
          BlockUnpack.unpackWords(bitWidth, words, chunk * bitWidth, values, chunk << 5);
        }
        int count = staged << 5;
        if (!(offset == 0 && !hasNegative && dstWidth * 8 == 64 - widthShift)) {
          finishValues(values, count);
        }
        if (dstWidth == 8) {
          MemorySegment.copy(values, 0, dst, NativeLayouts.LE_LONG, at, count);
        } else {
          int[] narrow = scratch.narrow;
          for (int i = 0; i < count; i++) {
            narrow[i] = (int) values[i];
          }
          MemorySegment.copy(narrow, 0, dst, NativeLayouts.LE_INT, at, count);
        }
        chunkByte += 4L * wordCount;
        at += (long) count * dstWidth;
        remaining -= staged;
      }
    }

    /** Applies {@link #finish} to the first {@code count} raw values of {@code values}. */
    private void finishValues(long[] values, int count) {
      for (int i = 0; i < count; i++) {
        values[i] = finish(values[i]);
      }
    }

    /**
     * Applies {@link #finish} in place to {@code count} raw block-unpacked values of {@code width}
     * bytes, in one tight loop; a codec without frame of reference or sign handling whose
     * destination is its own value width stores the raw values unchanged.
     */
    private void finishInPlace(MemorySegment dst, long from, int count, int width) {
      if (offset == 0 && !hasNegative && width * 8 == 64 - widthShift) {
        return;
      }
      long end = from + (long) count * width;
      if (width == 8) {
        for (long at = from; at < end; at += 8) {
          dst.set(NativeLayouts.LE_LONG, at, finish(dst.get(NativeLayouts.LE_LONG, at)));
        }
      } else {
        for (long at = from; at < end; at += 4) {
          long raw = dst.get(NativeLayouts.LE_INT, at) & 0xFFFFFFFFL;
          dst.set(NativeLayouts.LE_INT, at, (int) finish(raw));
        }
      }
    }

    /** The per-value path over {@code count} values from stream bit {@code bit}. */
    private void decodeValues(
        MemorySegment page,
        long bit,
        int count,
        MemorySegment dst,
        long dstByteOffset,
        int dstWidth) {
      // Values whose 9-byte window stays inside the page take the fast path; only the last few
      // values of a page can need the bounded tail load.
      long fastEndBit = fastEndBit(page);
      long end = dstByteOffset + (long) count * dstWidth;
      switch (dstWidth) {
        case 8 -> {
          for (long at = dstByteOffset; at < end; at += 8, bit += bitWidth) {
            dst.set(
                NativeLayouts.LE_LONG,
                at,
                bit <= fastEndBit ? unpack(page, bit) : unpackTail(page, bit));
          }
        }
        case 4 -> {
          for (long at = dstByteOffset; at < end; at += 4, bit += bitWidth) {
            long value = bit <= fastEndBit ? unpack(page, bit) : unpackTail(page, bit);
            dst.set(NativeLayouts.LE_INT, at, (int) value);
          }
        }
        default -> {
          for (long at = dstByteOffset; at < end; at += dstWidth, bit += bitWidth) {
            long value = bit <= fastEndBit ? unpack(page, bit) : unpackTail(page, bit);
            store(dst, at, dstWidth, value);
          }
        }
      }
    }

    @Override
    public long decodeOne(MemorySegment page, int offsetInPage) {
      long bit = checkedFirstBit(page, offsetInPage, 1);
      return bit <= fastEndBit(page) ? unpack(page, bit) : unpackTail(page, bit);
    }

    /** The last stream bit whose 9-byte window lies in the page, or -1 for a page below 9 bytes. */
    private static long fastEndBit(MemorySegment page) {
      return page.byteSize() >= 9 ? (page.byteSize() - 9) * 8 : -1;
    }

    @Override
    public void gather(
        MemorySegment page,
        MemorySegment positions,
        int from,
        int count,
        MemorySegment dst,
        long dstByteOffset) {
      if (count == 0) {
        return;
      }
      checkedFirstBit(page, largestGatherOffset(positions, from, count, sourceLocation), 1);
      long fastEndBit = fastEndBit(page);
      for (int i = 0; i < count; i++) {
        long bit = positions.get(NativeLayouts.LE_LONG, (long) (from + i) * 8) * bitWidth;
        dst.set(
            NativeLayouts.LE_LONG,
            dstByteOffset + (long) i * 8,
            bit <= fastEndBit ? unpack(page, bit) : unpackTail(page, bit));
      }
    }

    @Override
    public boolean decodeBits(
        MemorySegment page,
        int offsetInPage,
        int count,
        MemorySegment dst,
        long dstBit,
        boolean invert) {
      long bit = checkedFirstBit(page, offsetInPage, count);
      long fastEndBit = fastEndBit(page);
      boolean anySet = false;
      for (int i = 0; i < count; i++, bit += bitWidth) {
        long value = bit <= fastEndBit ? unpack(page, bit) : unpackTail(page, bit);
        anySet |= storeBit(dst, dstBit + i, value != 0, invert);
      }
      return invert && anySet;
    }

    /** The value at stream bit {@code bit}; the 9 bytes from its first byte lie in the page. */
    private long unpack(MemorySegment page, long bit) {
      long byteIndex = bit >>> 3;
      int shift = (int) (bit & 7);
      long raw = page.get(NativeLayouts.LE_LONG, byteIndex) >>> shift;
      if (shift + bitWidth > 64) {
        raw |= (page.get(ValueLayout.JAVA_BYTE, byteIndex + 8) & 0xFFL) << (64 - shift);
      }
      return finish(raw);
    }

    /** The value at stream bit {@code bit}, reading only the bytes the value occupies. */
    private long unpackTail(MemorySegment page, long bit) {
      long byteIndex = bit >>> 3;
      int shift = (int) (bit & 7);
      int bytes = (shift + bitWidth + 7) >>> 3;
      long raw = 0;
      for (int i = 0; i < bytes && i < 8; i++) {
        raw |= (page.get(ValueLayout.JAVA_BYTE, byteIndex + i) & 0xFFL) << (i << 3);
      }
      raw >>>= shift;
      if (bytes > 8) {
        raw |= (page.get(ValueLayout.JAVA_BYTE, byteIndex + 8) & 0xFFL) << (64 - shift);
      }
      return finish(raw);
    }

    private long finish(long raw) {
      long value = raw & mask;
      if (hasNegative && bitWidth < 64) {
        value = (value << (64 - bitWidth)) >> (64 - bitWidth);
      }
      value += offset;
      // Native adds the offset in the stored type: wrap to its width, then extend by signedness.
      return signed ? (value << widthShift) >> widthShift : (value << widthShift) >>> widthShift;
    }
  }

  /** A 16-byte constant: both words of the statistics minimum; zero pages. */
  private static final class WideConstant implements Codec {
    private final long low;
    private final long high;

    WideConstant(Int128 min) {
      this.low = min.low();
      this.high = min.high();
    }

    @Override
    public int code() {
      return CompressionType.CONSTANT.nativeCode();
    }

    @Override
    public long numValuesPerPage(int pageSize) {
      return Long.MAX_VALUE;
    }

    @Override
    public void decode(
        MemorySegment page,
        int offsetInPage,
        int count,
        MemorySegment dst,
        long dstByteOffset,
        int dstWidth) {
      requireWideDestination(dstWidth);
      long end = dstByteOffset + (long) count * WIDE_WIDTH;
      for (long at = dstByteOffset; at < end; at += WIDE_WIDTH) {
        dst.set(NativeLayouts.LE_LONG, at, low);
        dst.set(NativeLayouts.LE_LONG, at + 8, high);
      }
    }

    @Override
    public long decodeOne(MemorySegment page, int offsetInPage) {
      throw notAWord();
    }

    @Override
    public void gather(
        MemorySegment page,
        MemorySegment positions,
        int from,
        int count,
        MemorySegment dst,
        long dstByteOffset) {
      throw notAWord();
    }

    @Override
    public boolean decodeBits(
        MemorySegment page,
        int offsetInPage,
        int count,
        MemorySegment dst,
        long dstBit,
        boolean invert) {
      throw notAWord();
    }
  }

  /**
   * Native's 128-bit packer ({@code bitpacking_int128.cpp}): 32-value chunks of {@code 32 *
   * bitWidth} bits in which value {@code v} occupies bits {@code [v * bitWidth, (v + 1) *
   * bitWidth)} of the chunk's LSB-first stream over little-endian 32-bit words. Chunks are
   * contiguous, so as for {@link IntegerBitpacking} a page is one bit stream. A value is read as
   * two words from at most 17 bytes, sign-extended from {@code bitWidth} when the segment may hold
   * negative values, and the offset is added modulo 2^128.
   */
  private static final class WideBitpacking implements Codec {
    private final int bitWidth;
    private final boolean hasNegative;
    private final long offsetLow;
    private final long offsetHigh;
    private final String sourceLocation;

    WideBitpacking(WideBitpackInfo info, String sourceLocation) {
      if (info.bitWidth() == 0 || info.bitWidth() >= 128) {
        // Native stores a full-width layout UNCOMPRESSED and a zero-width one CONSTANT.
        throw new FormatException(
            sourceLocation
                + ": INT128 bit-packed width "
                + info.bitWidth()
                + " is never written by native; it stores such segments otherwise");
      }
      this.bitWidth = info.bitWidth();
      this.hasNegative = info.hasNegative();
      this.offsetLow = info.offsetLow();
      this.offsetHigh = info.offsetHigh();
      this.sourceLocation = sourceLocation;
    }

    @Override
    public int code() {
      return CompressionType.INTEGER_BITPACKING.nativeCode();
    }

    @Override
    public long numValuesPerPage(int pageSize) {
      return (long) pageSize * 8 / bitWidth;
    }

    @Override
    public void decode(
        MemorySegment page,
        int offsetInPage,
        int count,
        MemorySegment dst,
        long dstByteOffset,
        int dstWidth) {
      requireWideDestination(dstWidth);
      long bitsNeeded = (long) count * bitWidth;
      if (offsetInPage < 0
          || count < 0
          || (long) offsetInPage * bitWidth > page.byteSize() * 8 - bitsNeeded) {
        throw new FormatException(
            sourceLocation + ": bit-packed payload of " + bitsNeeded + " bits leaves the page");
      }
      long bit = (long) offsetInPage * bitWidth;
      // Values whose 17-byte window stays inside the page take the word path.
      long fastEndBit = page.byteSize() >= 17 ? (page.byteSize() - 17) * 8 : -1;
      long end = dstByteOffset + (long) count * WIDE_WIDTH;
      for (long at = dstByteOffset; at < end; at += WIDE_WIDTH, bit += bitWidth) {
        long byteIndex = bit >>> 3;
        int shift = (int) (bit & 7);
        long first;
        long second;
        long third;
        if (bit <= fastEndBit) {
          first = page.get(NativeLayouts.LE_LONG, byteIndex);
          second = page.get(NativeLayouts.LE_LONG, byteIndex + 8);
          third = page.get(ValueLayout.JAVA_BYTE, byteIndex + 16) & 0xFFL;
        } else {
          int bytes = (shift + bitWidth + 7) >>> 3;
          first = loadTail(page, byteIndex, Math.min(bytes, 8));
          second = bytes > 8 ? loadTail(page, byteIndex + 8, Math.min(bytes - 8, 8)) : 0;
          third = bytes > 16 ? page.get(ValueLayout.JAVA_BYTE, byteIndex + 16) & 0xFFL : 0;
        }
        long low = shift == 0 ? first : (first >>> shift) | (second << (64 - shift));
        long high = shift == 0 ? second : (second >>> shift) | (third << (64 - shift));
        if (bitWidth <= 64) {
          low = bitWidth == 64 ? low : low & ((1L << bitWidth) - 1);
          high = 0;
          if (hasNegative) {
            low = (low << (64 - bitWidth)) >> (64 - bitWidth);
            high = low >> 63;
          }
        } else {
          int highBits = bitWidth - 64;
          high &= (1L << highBits) - 1;
          if (hasNegative) {
            high = (high << (64 - highBits)) >> (64 - highBits);
          }
        }
        dst.set(NativeLayouts.LE_LONG, at, Int128Math.addLow(low, offsetLow));
        dst.set(
            NativeLayouts.LE_LONG, at + 8, Int128Math.addHigh(low, high, offsetLow, offsetHigh));
      }
    }

    private static long loadTail(MemorySegment page, long byteIndex, int bytes) {
      long value = 0;
      for (int i = 0; i < bytes; i++) {
        value |= (page.get(ValueLayout.JAVA_BYTE, byteIndex + i) & 0xFFL) << (i << 3);
      }
      return value;
    }

    @Override
    public long decodeOne(MemorySegment page, int offsetInPage) {
      throw notAWord();
    }

    @Override
    public void gather(
        MemorySegment page,
        MemorySegment positions,
        int from,
        int count,
        MemorySegment dst,
        long dstByteOffset) {
      throw notAWord();
    }

    @Override
    public boolean decodeBits(
        MemorySegment page,
        int offsetInPage,
        int count,
        MemorySegment dst,
        long dstBit,
        boolean invert) {
      throw notAWord();
    }
  }

  private static void requireWideDestination(int dstWidth) {
    if (dstWidth != WIDE_WIDTH) {
      throw new IllegalStateException("16-byte values decode into 16-byte slots, not " + dstWidth);
    }
  }

  private static IllegalStateException notAWord() {
    return new IllegalStateException(
        "16-byte bodies decode only into 16-byte slots; they are never dictionary offsets, "
            + "header words or bits");
  }

  /** One bit per value, LSB-first inside little-endian 64-bit words (native NullMask order). */
  private static final class BooleanBitpacking implements Codec {
    private final String sourceLocation;

    BooleanBitpacking(String sourceLocation) {
      this.sourceLocation = sourceLocation;
    }

    @Override
    public int code() {
      return CompressionType.BOOLEAN_BITPACKING.nativeCode();
    }

    @Override
    public long numValuesPerPage(int pageSize) {
      return (long) pageSize * 8;
    }

    private void checkBits(MemorySegment page, int offsetInPage, int count) {
      if (offsetInPage < 0 || count < 0 || (long) offsetInPage + count > page.byteSize() * 8) {
        throw new FormatException(
            sourceLocation + ": bit payload of " + count + " values leaves the page");
      }
    }

    @Override
    public void decode(
        MemorySegment page,
        int offsetInPage,
        int count,
        MemorySegment dst,
        long dstByteOffset,
        int dstWidth) {
      checkBits(page, offsetInPage, count);
      for (int i = 0; i < count; i++) {
        store(
            dst,
            dstByteOffset + (long) i * dstWidth,
            dstWidth,
            Validity.isValid(page, (long) offsetInPage + i) ? 1 : 0);
      }
    }

    @Override
    public long decodeOne(MemorySegment page, int offsetInPage) {
      checkBits(page, offsetInPage, 1);
      return Validity.isValid(page, offsetInPage) ? 1 : 0;
    }

    @Override
    public void gather(
        MemorySegment page,
        MemorySegment positions,
        int from,
        int count,
        MemorySegment dst,
        long dstByteOffset) {
      // Gathers serve dictionary offsets, which are integers; a one-bit body there is corrupt.
      throw new FormatException(
          sourceLocation + ": boolean bit-packed body cannot hold gathered integer values");
    }

    @Override
    public boolean decodeBits(
        MemorySegment page,
        int offsetInPage,
        int count,
        MemorySegment dst,
        long dstBit,
        boolean invert) {
      checkBits(page, offsetInPage, count);
      if (invert) {
        return Validity.copyInverted(page, offsetInPage, dst, dstBit, count);
      }
      Validity.copyRange(page, offsetInPage, dst, dstBit, count);
      return false;
    }
  }

  /**
   * ALP for {@code FLOAT} and {@code DOUBLE} segments, as native {@code
   * FloatCompression<T>::decompressFromPage} decodes it at {@code v0.22.1}. The data pages hold the
   * child segment: {@code CONSTANT} or {@code INTEGER_BITPACKING} over signed {@code INT32} ({@code
   * FLOAT}) or {@code INT64} ({@code DOUBLE}) encoded integers. Each encoded value {@code e}
   * decodes as {@code (T) (e * FACT[factor]) * FRAC[exponent]}: the product wraps in 64 bits like
   * native's {@code uint64_t} multiplication, the {@code long} to {@code T} conversion rounds to
   * nearest even like C++ on x86-64, and the multiplication runs in {@code T} arithmetic. The last
   * {@link #exceptionPages()} pages of the segment hold the exception records (the value, then a
   * {@code u32} position), {@link #recordsPerPage()} to a page and never straddling one; the column
   * segment patches them over decoded runs.
   */
  static final class Alp implements Codec {
    /** {@code FACT_ARR} of {@code third_party/alp/include/alp/constants.hpp}. */
    private static final long[] FACT = {
      1L,
      10L,
      100L,
      1_000L,
      10_000L,
      100_000L,
      1_000_000L,
      10_000_000L,
      100_000_000L,
      1_000_000_000L,
      10_000_000_000L,
      100_000_000_000L,
      1_000_000_000_000L,
      10_000_000_000_000L,
      100_000_000_000_000L,
      1_000_000_000_000_000L,
      10_000_000_000_000_000L,
      100_000_000_000_000_000L,
      1_000_000_000_000_000_000L
    };

    /** {@code Constants<float>::FRAC_ARR}; a Java float literal is the nearest float, as in C++. */
    private static final float[] FRAC_FLOAT = {
      1.0f,
      0.1f,
      0.01f,
      0.001f,
      0.0001f,
      0.00001f,
      0.000001f,
      0.0000001f,
      0.00000001f,
      0.000000001f,
      0.0000000001f
    };

    /** {@code Constants<double>::FRAC_ARR}. */
    private static final double[] FRAC_DOUBLE = {
      1.0,
      0.1,
      0.01,
      0.001,
      0.0001,
      0.00001,
      0.000001,
      0.0000001,
      0.00000001,
      0.000000001,
      0.0000000001,
      0.00000000001,
      0.000000000001,
      0.0000000000001,
      0.00000000000001,
      0.000000000000001,
      0.0000000000000001,
      0.00000000000000001,
      0.000000000000000001,
      0.0000000000000000001,
      0.00000000000000000001
    };

    /** {@code Constants<T>::MAX_EXPONENT}. */
    static final int MAX_EXPONENT_FLOAT = 10;

    static final int MAX_EXPONENT_DOUBLE = 18;

    private final Codec child;
    private final int valueWidth;
    private final int exponent;
    private final int factor;
    private final int exceptionCount;
    private final int exceptionPages;
    private final int recordsPerPage;
    private final String sourceLocation;

    private Alp(
        Codec child,
        int valueWidth,
        int exponent,
        int factor,
        int exceptionCount,
        int exceptionPages,
        String sourceLocation) {
      this.child = child;
      this.valueWidth = valueWidth;
      this.exponent = exponent;
      this.factor = factor;
      this.exceptionCount = exceptionCount;
      this.exceptionPages = exceptionPages;
      this.recordsPerPage = NativeFormat.PAGE_SIZE / recordBytes(valueWidth);
      this.sourceLocation = sourceLocation;
    }

    /** Bytes of one exception record: the value, then a {@code u32} position. */
    static int recordBytes(int valueWidth) {
      return valueWidth + 4;
    }

    static Alp open(
        int valueWidth, StorageMetadata.ColumnChunkMetadata metadata, String sourceLocation) {
      StorageMetadata.CompressionMetadata compression = metadata.compression();
      StorageMetadata.AlpMetadata alp = compression.alp();
      if (alp == null || compression.children().size() != 1) {
        throw new FormatException(sourceLocation + ": ALP metadata lacks its extras or child");
      }
      int maxExponent = valueWidth == 4 ? MAX_EXPONENT_FLOAT : MAX_EXPONENT_DOUBLE;
      if (alp.exponent() < 0 || alp.exponent() > maxExponent) {
        throw new FormatException(
            sourceLocation
                + ": ALP exponent "
                + alp.exponent()
                + " exceeds the maximum "
                + maxExponent);
      }
      if (alp.factor() < 0 || alp.factor() > alp.exponent()) {
        throw new FormatException(
            sourceLocation
                + ": ALP factor "
                + alp.factor()
                + " exceeds the exponent "
                + alp.exponent());
      }
      long count = alp.exceptionCount() & 0xFFFFFFFFL;
      long capacity = alp.exceptionCapacity() & 0xFFFFFFFFL;
      if (count > capacity) {
        throw new FormatException(
            sourceLocation
                + ": ALP exception count "
                + count
                + " exceeds the exception capacity "
                + capacity);
      }
      if (count > metadata.numValues()) {
        throw new FormatException(
            sourceLocation
                + ": ALP exception count "
                + count
                + " exceeds the value count "
                + metadata.numValues());
      }
      int perPage = NativeFormat.PAGE_SIZE / recordBytes(valueWidth);
      long exceptionPages = (capacity + perPage - 1) / perPage;
      PageRange range = metadata.pageRange();
      long declaredPages = range.isAbsent() ? 0 : range.numPages();
      if (exceptionPages > declaredPages) {
        throw new FormatException(
            sourceLocation
                + ": ALP exception pages "
                + exceptionPages
                + " exceed the segment's "
                + declaredPages
                + " pages");
      }
      StorageMetadata.CompressionMetadata childMetadata = compression.children().get(0);
      int childCode = childMetadata.compressionCode();
      Codec child;
      if (childCode == CompressionType.CONSTANT.nativeCode()) {
        child = new Constant(valueWidth, childMetadata.min(), sourceLocation);
      } else if (childCode == CompressionType.INTEGER_BITPACKING.nativeCode()) {
        CodecBitpackInfo info = bitpackInfo(childMetadata.min(), childMetadata.max(), true);
        if (info.bitWidth() > valueWidth * 8) {
          throw new FormatException(
              sourceLocation
                  + ": ALP child bit width "
                  + info.bitWidth()
                  + " exceeds the encoded width "
                  + valueWidth * 8);
        }
        child = new IntegerBitpacking(info, valueWidth, true, sourceLocation);
        long valuesPerPage = child.numValuesPerPage(NativeFormat.PAGE_SIZE);
        long dataPages = declaredPages - exceptionPages;
        if (metadata.numValues() > 0
            && valuesPerPage != Long.MAX_VALUE
            && (metadata.numValues() - 1) / valuesPerPage + 1 > dataPages) {
          throw new FormatException(
              sourceLocation
                  + ": ALP child needs more than the "
                  + dataPages
                  + " data pages before the exception pages");
        }
      } else {
        throw new FormatException(
            sourceLocation
                + ": ALP child codec "
                + name(childCode)
                + " is neither CONSTANT nor INTEGER_BITPACKING");
      }
      return new Alp(
          child,
          valueWidth,
          alp.exponent(),
          alp.factor(),
          (int) count,
          (int) exceptionPages,
          sourceLocation);
    }

    int exceptionCount() {
      return exceptionCount;
    }

    /** Pages at the end of the segment's page range holding the exception records. */
    int exceptionPages() {
      return exceptionPages;
    }

    int recordsPerPage() {
      return recordsPerPage;
    }

    int valueWidth() {
      return valueWidth;
    }

    @Override
    public int code() {
      return CompressionType.ALP.nativeCode();
    }

    @Override
    public long numValuesPerPage(int pageSize) {
      return child.numValuesPerPage(pageSize);
    }

    @Override
    public int blockValues() {
      return child.blockValues();
    }

    @Override
    public void decode(
        MemorySegment page,
        int offsetInPage,
        int count,
        MemorySegment dst,
        long dstByteOffset,
        int dstWidth) {
      decode(page, offsetInPage, count, dst, dstByteOffset, dstWidth, null);
    }

    @Override
    public void decode(
        MemorySegment page,
        int offsetInPage,
        int count,
        MemorySegment dst,
        long dstByteOffset,
        int dstWidth,
        UnpackScratch scratch) {
      if (dstWidth != valueWidth) {
        throw new IllegalArgumentException(
            "ALP decodes at its value width " + valueWidth + ", not " + dstWidth);
      }
      // The child writes the encoded integers in place; each is then replaced by its value.
      child.decode(page, offsetInPage, count, dst, dstByteOffset, valueWidth, scratch);
      long fact = FACT[factor];
      long end = dstByteOffset + (long) count * valueWidth;
      if (valueWidth == 4) {
        float frac = FRAC_FLOAT[exponent];
        for (long at = dstByteOffset; at < end; at += 4) {
          long product = dst.get(NativeLayouts.LE_INT, at) * fact;
          dst.set(NativeLayouts.LE_INT, at, Float.floatToRawIntBits((float) product * frac));
        }
      } else {
        double frac = FRAC_DOUBLE[exponent];
        for (long at = dstByteOffset; at < end; at += 8) {
          long product = dst.get(NativeLayouts.LE_LONG, at) * fact;
          dst.set(NativeLayouts.LE_LONG, at, Double.doubleToRawLongBits((double) product * frac));
        }
      }
    }

    @Override
    public long decodeOne(MemorySegment page, int offsetInPage) {
      throw new FormatException(sourceLocation + ": an ALP body cannot serve sparse integer reads");
    }

    @Override
    public void gather(
        MemorySegment page,
        MemorySegment positions,
        int from,
        int count,
        MemorySegment dst,
        long dstByteOffset) {
      throw new FormatException(sourceLocation + ": an ALP body cannot serve gathered reads");
    }

    @Override
    public boolean decodeBits(
        MemorySegment page,
        int offsetInPage,
        int count,
        MemorySegment dst,
        long dstBit,
        boolean invert) {
      throw new FormatException(sourceLocation + ": an ALP body has no one-bit values");
    }
  }
}
