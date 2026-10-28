package io.github.semyonsinchenko.ladybug4j.common.vector;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemorySizes;
import java.util.Objects;

/**
 * Immutable, validated physical-layout metadata of a {@link ValueVector}. A layout describes one of
 * a small finite set of physical forms without using Java or Arrow ordinals:
 *
 * <ul>
 *   <li>{@code BOOLEAN}: bit-packed values over a validity-style LSB-first bitmap;
 *   <li>{@code FIXED_WIDTH}: little-endian values with a checked byte width;
 *   <li>{@code UTF8}: int32 offsets plus a cursor-grown byte data region;
 *   <li>{@code INTERNAL_ID}: named uint64 table-ID and offset components;
 *   <li>{@code UNSUPPORTED}: a nested/extension form that every construction path rejects before
 *       any allocation.
 * </ul>
 *
 * <p>Sizing methods reject invalid capacities and overflow before any reservation is made. Two
 * layouts with the same form, byte width, nullability, and unsupported kind are equal, so layouts
 * have stable value identities.
 *
 * <p>Lifetime: immutable metadata ({@code IMMUTABLE_PLAN}); no state, no buffers.
 */
public final class VectorLayout {

  /** The compatibility default capacity of chunks and vectors. */
  public static final int DEFAULT_CAPACITY = 2048;

  /** The largest supported capacity; rejected capacities never reserve memory. */
  static final int MAX_CAPACITY = 1_000_000_000;

  /** The largest accepted fixed byte width. */
  private static final int MAX_BYTE_WIDTH = 64;

  /** The physical form of vectors carrying this layout. */
  public enum Form {
    BOOLEAN,
    FIXED_WIDTH,
    UTF8,
    INTERNAL_ID,
    UNSUPPORTED
  }

  private final Form form;
  private final int byteWidth;
  private final boolean nullable;
  private final String unsupportedKind;

  private VectorLayout(Form form, int byteWidth, boolean nullable, String unsupportedKind) {
    this.form = form;
    this.byteWidth = byteWidth;
    this.nullable = nullable;
    this.unsupportedKind = unsupportedKind;
  }

  /** A layout for bit-packed Boolean values. */
  public static VectorLayout booleanLayout(boolean nullable) {
    return new VectorLayout(Form.BOOLEAN, 0, nullable, null);
  }

  /**
   * A layout for little-endian fixed-width values of {@code byteWidth} bytes, accepting any width
   * from 1 through 64.
   */
  public static VectorLayout fixedWidth(int byteWidth, boolean nullable) {
    if (byteWidth < 1 || byteWidth > MAX_BYTE_WIDTH) {
      throw new IllegalArgumentException(
          "fixed byte width must be between 1 and " + MAX_BYTE_WIDTH + ": " + byteWidth);
    }
    return new VectorLayout(Form.FIXED_WIDTH, byteWidth, nullable, null);
  }

  /** A layout for UTF-8 strings as int32 offsets plus cursor-grown byte data; non-nullable. */
  public static VectorLayout utf8() {
    return utf8(false);
  }

  /**
   * A layout for UTF-8 strings as int32 offsets plus cursor-grown byte data. A nullable layout
   * carries an Arrow-polarity validity bitmap so empty and null values stay distinguishable even
   * with a zero-length data region.
   */
  public static VectorLayout utf8(boolean nullable) {
    return new VectorLayout(Form.UTF8, 0, nullable, null);
  }

  /**
   * A layout for internal identifiers as named uint64 table-ID and offset components; non-nullable.
   */
  public static VectorLayout internalId() {
    return internalId(false);
  }

  /**
   * A layout for internal identifiers as named uint64 table-ID and offset components. A nullable
   * layout carries an Arrow-polarity validity bitmap.
   */
  public static VectorLayout internalId(boolean nullable) {
    return new VectorLayout(Form.INTERNAL_ID, 0, nullable, null);
  }

  /**
   * The nullable execution layout of a physical type: bit-packed booleans, fixed widths from the
   * contract table, UTF-8 strings, and internal IDs. Every other physical type gets an unsupported
   * layout named after it.
   */
  public static VectorLayout forPhysicalType(PhysicalTypeId type) {
    return switch (type) {
      case BOOL -> booleanLayout(true);
      case INT64, INT32, INT16, INT8, UINT64, UINT32, UINT16, UINT8, DOUBLE, FLOAT ->
          fixedWidth(type.width(), true);
      case STRING -> utf8(true);
      case INTERNAL_ID -> internalId();
      case ANY,
          INT128,
          INTERVAL,
          ALP_EXCEPTION_FLOAT,
          ALP_EXCEPTION_DOUBLE,
          UINT128,
          JSON,
          LIST,
          ARRAY,
          STRUCT,
          POINTER ->
          unsupported(type.name());
    };
  }

  /**
   * A layout for a nested/extension form that every construction path rejects before allocating.
   */
  public static VectorLayout unsupported(String kind) {
    if (kind == null || kind.isBlank()) {
      throw new IllegalArgumentException("unsupported layout kind must be named");
    }
    return new VectorLayout(Form.UNSUPPORTED, 0, false, kind);
  }

  /** The physical form. */
  public Form form() {
    return form;
  }

  /**
   * The fixed byte width; only defined for {@link Form#FIXED_WIDTH}.
   *
   * @throws IllegalStateException for every other form
   */
  public int byteWidth() {
    if (form != Form.FIXED_WIDTH) {
      throw new IllegalStateException("byte width is only defined for FIXED_WIDTH, got " + form);
    }
    return byteWidth;
  }

  /** Whether vectors of this layout carry an Arrow-polarity validity buffer. */
  public boolean nullable() {
    return nullable;
  }

  /**
   * The named nested/extension kind; only defined for {@link Form#UNSUPPORTED}.
   *
   * @throws IllegalStateException for every other form
   */
  public String unsupportedKind() {
    if (form != Form.UNSUPPORTED) {
      throw new IllegalStateException(
          "unsupported kind is only defined for UNSUPPORTED, got " + form);
    }
    return unsupportedKind;
  }

  /** Whether vectors of this layout can be allocated at all. */
  public boolean isSupported() {
    return form != Form.UNSUPPORTED;
  }

  /** Rejects capacities below one or above one billion before any sizing or reservation. */
  public static void checkCapacity(int capacity) {
    if (capacity < 1 || capacity > MAX_CAPACITY) {
      throw new IllegalArgumentException(
          "capacity must be between 1 and " + MAX_CAPACITY + ": " + capacity);
    }
  }

  /**
   * The byte size of the fixed-width data region or the Boolean value bitmap. UTF-8 data is
   * cursor-grown and internal-ID vectors have named components instead, so those forms have no
   * fixed data region.
   *
   * @throws IllegalStateException for {@link Form#UTF8}, {@link Form#INTERNAL_ID}, and {@link
   *     Form#UNSUPPORTED}
   */
  public long dataBytes(int capacity) {
    checkCapacity(capacity);
    return switch (form) {
      case FIXED_WIDTH -> MemorySizes.checkedMultiply((long) capacity, byteWidth);
      case BOOLEAN -> (capacity + 7L) >>> 3;
      case UTF8, INTERNAL_ID, UNSUPPORTED ->
          throw new IllegalStateException("no fixed data region for " + form + " layouts");
    };
  }

  /** The byte size of the Arrow-polarity validity bitmap; zero for non-nullable layouts. */
  public long validityBytes(int capacity) {
    checkCapacity(capacity);
    return nullable ? ((capacity + 7L) >>> 3) : 0;
  }

  /** The byte size of the UTF-8 int32 offset region; zero for every other form. */
  public long offsetBytes(int capacity) {
    checkCapacity(capacity);
    return form == Form.UTF8 ? MemorySizes.checkedMultiply(capacity + 1L, 4L) : 0;
  }

  /** The byte size of the internal-ID table-ID component; zero for every other form. */
  public long tableIdBytes(int capacity) {
    checkCapacity(capacity);
    return form == Form.INTERNAL_ID ? MemorySizes.checkedMultiply((long) capacity, 8L) : 0;
  }

  /** The byte size of the internal-ID offset component; zero for every other form. */
  public long idOffsetBytes(int capacity) {
    checkCapacity(capacity);
    return form == Form.INTERNAL_ID ? MemorySizes.checkedMultiply((long) capacity, 8L) : 0;
  }

  @Override
  public boolean equals(Object other) {
    if (this == other) {
      return true;
    }
    if (!(other instanceof VectorLayout layout)) {
      return false;
    }
    return form == layout.form
        && byteWidth == layout.byteWidth
        && nullable == layout.nullable
        && Objects.equals(unsupportedKind, layout.unsupportedKind);
  }

  @Override
  public int hashCode() {
    return Objects.hash(form, byteWidth, nullable, unsupportedKind);
  }

  @Override
  public String toString() {
    return "VectorLayout["
        + form
        + (form == Form.FIXED_WIDTH ? " width=" + byteWidth : "")
        + (nullable ? " nullable" : "")
        + (form == Form.UNSUPPORTED ? " kind=" + unsupportedKind : "")
        + "]";
  }
}
