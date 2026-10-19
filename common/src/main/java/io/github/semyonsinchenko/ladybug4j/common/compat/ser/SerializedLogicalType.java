package io.github.semyonsinchenko.ladybug4j.common.compat.ser;

/**
 * The serialized identity of one native {@code LogicalType} as written by {@code v0.21.1} {@code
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

  /** Native {@code LogicalTypeID}/{@code PhysicalTypeID} codes of the W0-decodable value bodies. */
  public static final int LOGICAL_BOOL = 22;

  public static final int LOGICAL_INT64 = 23;
  public static final int LOGICAL_INT32 = 24;
  public static final int LOGICAL_INT16 = 25;
  public static final int LOGICAL_INT8 = 26;
  public static final int LOGICAL_UINT64 = 27;
  public static final int LOGICAL_UINT32 = 28;
  public static final int LOGICAL_UINT16 = 29;
  public static final int LOGICAL_UINT8 = 30;
  public static final int LOGICAL_DOUBLE = 32;
  public static final int LOGICAL_FLOAT = 33;
  public static final int LOGICAL_DECIMAL = 41;
  public static final int LOGICAL_STRING = 50;

  public static final int PHYSICAL_ANY = 0;
  public static final int PHYSICAL_BOOL = 1;
  public static final int PHYSICAL_INT64 = 2;
  public static final int PHYSICAL_INT32 = 3;
  public static final int PHYSICAL_INT16 = 4;
  public static final int PHYSICAL_INT8 = 5;
  public static final int PHYSICAL_UINT64 = 6;
  public static final int PHYSICAL_UINT32 = 7;
  public static final int PHYSICAL_UINT16 = 8;
  public static final int PHYSICAL_UINT8 = 9;
  public static final int PHYSICAL_INT128 = 10;
  public static final int PHYSICAL_DOUBLE = 11;
  public static final int PHYSICAL_FLOAT = 12;
  public static final int PHYSICAL_INTERVAL = 13;
  public static final int PHYSICAL_INTERNAL_ID = 14;
  public static final int PHYSICAL_ALP_EXCEPTION_FLOAT = 15;
  public static final int PHYSICAL_ALP_EXCEPTION_DOUBLE = 16;
  public static final int PHYSICAL_UINT128 = 17;
  public static final int PHYSICAL_STRING = 20;
  public static final int PHYSICAL_JSON = 21;
  public static final int PHYSICAL_LIST = 22;
  public static final int PHYSICAL_ARRAY = 23;
  public static final int PHYSICAL_STRUCT = 24;
  public static final int PHYSICAL_POINTER = 25;

  /** Native {@code TypeCategory} codes. */
  public static final int CATEGORY_INTERNAL = 0;

  public static final int CATEGORY_UDT = 1;

  /** Encoded width of the fixed logical-type prefix. */
  public static final int NATIVE_PREFIX_BYTES = 3;

  /** The physical payload width of one non-null value, or -1 when not a decodable fixed width. */
  public static int fixedPayloadBytes(int physicalCode) {
    return switch (physicalCode) {
      case PHYSICAL_BOOL, PHYSICAL_INT8, PHYSICAL_UINT8 -> 1;
      case PHYSICAL_INT16, PHYSICAL_UINT16 -> 2;
      case PHYSICAL_FLOAT, PHYSICAL_INT32, PHYSICAL_UINT32 -> 4;
      case PHYSICAL_DOUBLE, PHYSICAL_INT64, PHYSICAL_UINT64 -> 8;
      default -> -1;
    };
  }

  /** Decodes the fixed logical-type prefix from {@code reader}. */
  public static SerializedLogicalType decode(FormatReader reader) {
    return new SerializedLogicalType(reader.readU8(), reader.readU8(), reader.readU8());
  }

  /** Whether {@code logicalCode} belongs to the pinned v0.21.1 enumeration. */
  public static boolean isKnownLogicalCode(int logicalCode) {
    return logicalCode == 0
        || logicalCode >= 10 && logicalCode <= 13
        || logicalCode >= 22 && logicalCode <= 43
        || logicalCode >= 50 && logicalCode <= 56
        || logicalCode >= 58 && logicalCode <= 60;
  }

  /** Whether {@code physicalCode} belongs to the pinned v0.21.1 enumeration. */
  public static boolean isKnownPhysicalCode(int physicalCode) {
    return physicalCode >= PHYSICAL_ANY && physicalCode <= PHYSICAL_UINT128
        || physicalCode >= PHYSICAL_STRING && physicalCode <= PHYSICAL_POINTER;
  }

  /**
   * Whether W0 decodes this type's value bodies. Only fixture-backed INT64 and STRING values are
   * materialized; every other valid v0.21.1 type is grammar-walked into a typed opaque descriptor.
   */
  public boolean decodableValueBody() {
    if (categoryCode != CATEGORY_INTERNAL) {
      return false;
    }
    return logicalCode == LOGICAL_INT64 && physicalCode == PHYSICAL_INT64
        || logicalCode == LOGICAL_STRING && physicalCode == PHYSICAL_STRING;
  }

  /** The number of payload bytes one non-null value of this type occupies when decodable. */
  public int fixedPayloadBytes() {
    return fixedPayloadBytes(physicalCode);
  }

  /** A stable human name for the logical code, or {@code LOGICAL<code>} when unknown. */
  public String logicalName() {
    return switch (logicalCode) {
      case 0 -> "ANY";
      case 10 -> "NODE";
      case 11 -> "REL";
      case 12 -> "RECURSIVE_REL";
      case 13 -> "SERIAL";
      case LOGICAL_BOOL -> "BOOL";
      case LOGICAL_INT64 -> "INT64";
      case LOGICAL_INT32 -> "INT32";
      case LOGICAL_INT16 -> "INT16";
      case LOGICAL_INT8 -> "INT8";
      case LOGICAL_UINT64 -> "UINT64";
      case LOGICAL_UINT32 -> "UINT32";
      case LOGICAL_UINT16 -> "UINT16";
      case LOGICAL_UINT8 -> "UINT8";
      case 31 -> "INT128";
      case LOGICAL_DOUBLE -> "DOUBLE";
      case LOGICAL_FLOAT -> "FLOAT";
      case 34 -> "DATE";
      case 35 -> "TIMESTAMP";
      case 36 -> "TIMESTAMP_SEC";
      case 37 -> "TIMESTAMP_MS";
      case 38 -> "TIMESTAMP_NS";
      case 39 -> "TIMESTAMP_TZ";
      case 40 -> "INTERVAL";
      case LOGICAL_DECIMAL -> "DECIMAL";
      case 42 -> "INTERNAL_ID";
      case 43 -> "UINT128";
      case LOGICAL_STRING -> "STRING";
      case 51 -> "BLOB";
      case 52 -> "LIST";
      case 53 -> "ARRAY";
      case 54 -> "STRUCT";
      case 55 -> "MAP";
      case 56 -> "UNION";
      case 58 -> "POINTER";
      case 59 -> "UUID";
      case 60 -> "JSON";
      default -> "LOGICAL<" + logicalCode + ">";
    };
  }

  /** A stable human name for the physical code, or {@code PHYSICAL<code>} when unknown. */
  public String physicalName() {
    return switch (physicalCode) {
      case PHYSICAL_ANY -> "ANY";
      case PHYSICAL_BOOL -> "BOOL";
      case PHYSICAL_INT64 -> "INT64";
      case PHYSICAL_INT32 -> "INT32";
      case PHYSICAL_INT16 -> "INT16";
      case PHYSICAL_INT8 -> "INT8";
      case PHYSICAL_UINT64 -> "UINT64";
      case PHYSICAL_UINT32 -> "UINT32";
      case PHYSICAL_UINT16 -> "UINT16";
      case PHYSICAL_UINT8 -> "UINT8";
      case PHYSICAL_INT128 -> "INT128";
      case PHYSICAL_DOUBLE -> "DOUBLE";
      case PHYSICAL_FLOAT -> "FLOAT";
      case PHYSICAL_INTERVAL -> "INTERVAL";
      case PHYSICAL_INTERNAL_ID -> "INTERNAL_ID";
      case 15 -> "ALP_EXCEPTION_FLOAT";
      case 16 -> "ALP_EXCEPTION_DOUBLE";
      case PHYSICAL_UINT128 -> "UINT128";
      case PHYSICAL_STRING -> "STRING";
      case PHYSICAL_JSON -> "JSON";
      case PHYSICAL_LIST -> "LIST";
      case PHYSICAL_ARRAY -> "ARRAY";
      case PHYSICAL_STRUCT -> "STRUCT";
      case PHYSICAL_POINTER -> "POINTER";
      default -> "PHYSICAL<" + physicalCode + ">";
    };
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
