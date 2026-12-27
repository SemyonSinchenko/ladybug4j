package io.github.semyonsinchenko.ladybug4j.common.compat.ser;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.LogicalTypeUtils;

/**
 * The serialized identity of one native {@code LogicalType} as written by {@code v0.22.1} {@code
 * LogicalType::serialize}: the one-byte logical type ID, the one-byte physical type ID, and the
 * one-byte type category, followed by extra-type-info bytes this model does not interpret. The
 * codes are carried explicitly; declaration order anywhere can never change them.
 *
 * <p>This is the one shared serialized-type vocabulary for every reader of native bytes: the WAL
 * value decoder and the catalog logical-type frames both decode their three-byte prefix with this
 * record, so the readers cannot grow second native type vocabularies.
 *
 * <p>A type is {@linkplain #decodableValueBody() decodable} when its value payloads are fixed
 * primitive fields or native strings whose encoding W0 pins and whose extra-type-info section is
 * provably absent. Everything else - nested lists, arrays, structs, decimals, UDTs, internal IDs,
 * and all unknown codes - keeps a valid but opaque body: the identity is reported, the content is
 * never guessed.
 *
 * <p>Lifetime: immutable metadata ({@code IMMUTABLE_PLAN}).
 */
public record SerializedLogicalType(int logicalCode, int physicalCode, int categoryCode) {

  /** Native {@code TypeCategory} codes. */
  public static final int CATEGORY_INTERNAL = 0;

  public static final int CATEGORY_UDT = 1;

  /** Encoded width of the fixed logical-type prefix. */
  public static final int NATIVE_PREFIX_BYTES = 3;

  /**
   * Maps this serialized identity of a type without extra information. Unknown codes are malformed
   * input; decimal, nested, and user-defined identities, and physical codes that disagree with the
   * logical code, are well-formed types this mapping cannot represent without their extra bytes.
   */
  public LogicalType toLogicalType() {
    LogicalTypeId id = LogicalTypeUtils.logicalByCode(logicalCode);
    if (categoryCode != CATEGORY_INTERNAL) {
      throw new UnsupportedFormatException("user-defined type " + this + " has no mapping");
    }
    if (id == LogicalTypeId.DECIMAL || LogicalTypeUtils.isNested(id)) {
      throw new UnsupportedFormatException(id + " needs extra type information");
    }
    if (id.physicalType().nativeCode() != physicalCode) {
      throw new FormatException("physical type code " + physicalCode + " does not match " + id);
    }
    return LogicalType.of(id);
  }

  /**
   * The physical payload width of one non-null value, or -1 when not a W0-decodable fixed width. W0
   * decodes only the primitive fixed widths; wider fixed types ({@code INT128}, {@code INTERVAL},
   * {@code INTERNAL_ID}, {@code UINT128}, {@code JSON}, ALP exceptions) stay opaque.
   */
  public static int fixedPayloadBytes(int physicalCode) {
    PhysicalTypeId id = LogicalTypeUtils.physicalOrNull(physicalCode);
    if (id == null) {
      return -1;
    }
    return switch (id) {
      case BOOL, INT8, UINT8, INT16, UINT16, INT32, UINT32, FLOAT, INT64, UINT64, DOUBLE ->
          id.width();
      case ANY,
          INT128,
          INTERVAL,
          INTERNAL_ID,
          ALP_EXCEPTION_FLOAT,
          ALP_EXCEPTION_DOUBLE,
          UINT128,
          STRING,
          JSON,
          LIST,
          ARRAY,
          STRUCT,
          POINTER ->
          -1;
    };
  }

  /** Decodes the fixed logical-type prefix from {@code reader}. */
  public static SerializedLogicalType decode(FormatReader reader) {
    return new SerializedLogicalType(reader.readU8(), reader.readU8(), reader.readU8());
  }

  /** Whether {@code logicalCode} belongs to the pinned v0.22.1 enumeration. */
  public static boolean isKnownLogicalCode(int logicalCode) {
    return LogicalTypeUtils.logicalOrNull(logicalCode) != null;
  }

  /** Whether {@code physicalCode} belongs to the pinned v0.22.1 enumeration. */
  public static boolean isKnownPhysicalCode(int physicalCode) {
    return LogicalTypeUtils.physicalOrNull(physicalCode) != null;
  }

  /**
   * Whether W0 decodes this type's value bodies. Only fixture-backed INT64 and STRING values are
   * materialized; every other valid v0.22.1 type is grammar-walked into a typed opaque descriptor.
   */
  public boolean decodableValueBody() {
    if (categoryCode != CATEGORY_INTERNAL) {
      return false;
    }
    return logicalCode == LogicalTypeId.INT64.nativeCode()
            && physicalCode == PhysicalTypeId.INT64.nativeCode()
        || logicalCode == LogicalTypeId.STRING.nativeCode()
            && physicalCode == PhysicalTypeId.STRING.nativeCode();
  }

  /** The number of payload bytes one non-null value of this type occupies when decodable. */
  public int fixedPayloadBytes() {
    return fixedPayloadBytes(physicalCode);
  }

  /** A stable human name for the logical code, or {@code LOGICAL<code>} when unknown. */
  public String logicalName() {
    return LogicalTypeUtils.nameOrUnknown(logicalCode);
  }

  /** A stable human name for the physical code, or {@code PHYSICAL<code>} when unknown. */
  public String physicalName() {
    return LogicalTypeUtils.physicalNameOrUnknown(physicalCode);
  }

  /** Stable human name for the type category: {@code INTERNAL} or {@code UDT}. */
  public String categoryName() {
    return categoryCode == CATEGORY_INTERNAL ? "INTERNAL" : "UDT";
  }

  /** Compact stable rendering used by reports, e.g. {@code STRING(STRING)}. */
  @Override
  public String toString() {
    return logicalName() + "(" + physicalName() + ")";
  }
}
