package io.github.semyonsinchenko.ladybug4j.common.contract;

/**
 * The native type vocabulary of Ladybug {@code v0.22.1} and Ladybug4j's support for it, written as
 * tables. Human-owned: edits need a maintainer update of {@code contract.sha256}. Native facts and
 * their tag citations are recorded in {@code fixtures/native-v49/provenance/contract-types-native-facts.md}.
 */
public final class Types {

  /** The width of a physical type that native gives no fixed size. */
  public static final int VARIABLE = -1;

  private Types() {}

  /**
   * Native {@code common::LogicalTypeID}: {@code uint8} code, {@code LogicalTypeUtils::toString}
   * name (the constant name), {@code LogicalType::getPhysicalType}, the Arrow format of {@code
   * ArrowConverter::setArrowFormat}, the Ladybug4j support class, and the change that introduced
   * that class.
   */
  public enum LogicalTypeId {
    //               code  physical                      arrow                                 support               since
    ANY(               0,  PhysicalTypeId.ANY,           ArrowFormat.NOT_EXPORTABLE,           TypeSupport.CATALOG,  "06"),
    NODE(             10,  PhysicalTypeId.STRUCT,        ArrowFormat.STRUCT,                   TypeSupport.QUERY,   "113"),
    REL(              11,  PhysicalTypeId.STRUCT,        ArrowFormat.STRUCT,                   TypeSupport.QUERY,   "113"),
    RECURSIVE_REL(    12,  PhysicalTypeId.STRUCT,        ArrowFormat.STRUCT,                   TypeSupport.QUERY,   "114"),
    SERIAL(           13,  PhysicalTypeId.INT64,         ArrowFormat.INT64,                    TypeSupport.QUERY,    "121"),
    BOOL(             22,  PhysicalTypeId.BOOL,          ArrowFormat.BOOLEAN,                  TypeSupport.QUERY,    "19"),
    INT64(            23,  PhysicalTypeId.INT64,         ArrowFormat.INT64,                    TypeSupport.QUERY,    "19"),
    INT32(            24,  PhysicalTypeId.INT32,         ArrowFormat.INT32,                    TypeSupport.QUERY,    "121"),
    INT16(            25,  PhysicalTypeId.INT16,         ArrowFormat.INT16,                    TypeSupport.QUERY,    "121"),
    INT8(             26,  PhysicalTypeId.INT8,          ArrowFormat.INT8,                     TypeSupport.QUERY,    "121"),
    UINT64(           27,  PhysicalTypeId.UINT64,        ArrowFormat.UINT64,                   TypeSupport.QUERY,    "121"),
    UINT32(           28,  PhysicalTypeId.UINT32,        ArrowFormat.UINT32,                   TypeSupport.QUERY,    "121"),
    UINT16(           29,  PhysicalTypeId.UINT16,        ArrowFormat.UINT16,                   TypeSupport.QUERY,    "121"),
    UINT8(            30,  PhysicalTypeId.UINT8,         ArrowFormat.UINT8,                    TypeSupport.QUERY,    "121"),
    INT128(           31,  PhysicalTypeId.INT128,        ArrowFormat.DECIMAL128_38_0,          TypeSupport.RESULT,   "42.1"),
    DOUBLE(           32,  PhysicalTypeId.DOUBLE,        ArrowFormat.DOUBLE,                   TypeSupport.QUERY,    "122"),
    FLOAT(            33,  PhysicalTypeId.FLOAT,         ArrowFormat.FLOAT,                    TypeSupport.QUERY,    "122"),
    DATE(             34,  PhysicalTypeId.INT32,         ArrowFormat.DATE_DAY,                 TypeSupport.QUERY,    "19"),
    TIMESTAMP(        35,  PhysicalTypeId.INT64,         ArrowFormat.TIMESTAMP_MICRO,          TypeSupport.CATALOG,  "06"),
    TIMESTAMP_SEC(    36,  PhysicalTypeId.INT64,         ArrowFormat.TIMESTAMP_SEC,            TypeSupport.CATALOG,  "06"),
    TIMESTAMP_MS(     37,  PhysicalTypeId.INT64,         ArrowFormat.TIMESTAMP_MILLI,          TypeSupport.CATALOG,  "06"),
    TIMESTAMP_NS(     38,  PhysicalTypeId.INT64,         ArrowFormat.TIMESTAMP_NANO,           TypeSupport.CATALOG,  "06"),
    TIMESTAMP_TZ(     39,  PhysicalTypeId.INT64,         ArrowFormat.TIMESTAMP_MICRO_UTC,      TypeSupport.CATALOG,  "06"),
    INTERVAL(         40,  PhysicalTypeId.INTERVAL,      ArrowFormat.DURATION_MICRO,           TypeSupport.CATALOG,  "06"),
    // No physical type: native derives it from the precision (<=4 INT16, <=9 INT32, <=18 INT64, <=38 INT128).
    DECIMAL(          41,  null,                         ArrowFormat.DECIMAL,                  TypeSupport.CATALOG,  "06"),
    // Arrow: a struct of INT64 children "offset" and "table".
    INTERNAL_ID(      42,  PhysicalTypeId.INTERNAL_ID,   ArrowFormat.STRUCT,                   TypeSupport.QUERY,    "19"),
    UINT128(          43,  PhysicalTypeId.UINT128,       ArrowFormat.NOT_EXPORTABLE,           TypeSupport.CATALOG,  "06"),
    STRING(           50,  PhysicalTypeId.STRING,        ArrowFormat.UTF8,                     TypeSupport.QUERY,    "19"),
    BLOB(             51,  PhysicalTypeId.STRING,        ArrowFormat.BINARY,                   TypeSupport.CATALOG,  "06"),
    LIST(             52,  PhysicalTypeId.LIST,          ArrowFormat.LIST,                     TypeSupport.QUERY,    "109"),
    ARRAY(            53,  PhysicalTypeId.ARRAY,         ArrowFormat.FIXED_SIZE_LIST,          TypeSupport.QUERY,    "109"),
    STRUCT(           54,  PhysicalTypeId.STRUCT,        ArrowFormat.STRUCT,                   TypeSupport.QUERY,     "112"),
    MAP(              55,  PhysicalTypeId.LIST,          ArrowFormat.MAP,                      TypeSupport.QUERY,     "112"),
    UNION(            56,  PhysicalTypeId.STRUCT,        ArrowFormat.UNION,                    TypeSupport.QUERY,     "112"),
    POINTER(          58,  PhysicalTypeId.POINTER,       ArrowFormat.NOT_EXPORTABLE,           TypeSupport.CATALOG,  "06"),
    // Arrow: carries the "arrow.uuid" extension name metadata.
    UUID(             59,  PhysicalTypeId.INT128,        ArrowFormat.UUID,                     TypeSupport.CATALOG,  "06"),
    JSON(             60,  PhysicalTypeId.JSON,          ArrowFormat.NOT_EXPORTABLE,           TypeSupport.CATALOG,  "06");

    private final int nativeCode;
    private final PhysicalTypeId physicalType;
    private final ArrowFormat arrowFormat;
    private final TypeSupport support;
    private final String since;

    LogicalTypeId(int nativeCode, PhysicalTypeId physicalType, ArrowFormat arrowFormat, TypeSupport support, String since) {
      this.nativeCode = nativeCode;
      this.physicalType = physicalType;
      this.arrowFormat = arrowFormat;
      this.support = support;
      this.since = since;
    }

    /** The native {@code uint8} code. */
    public int nativeCode() {
      return nativeCode;
    }

    /** Native {@code LogicalType::getPhysicalType}, or {@code null} for {@link #DECIMAL}. */
    public PhysicalTypeId physicalType() {
      return physicalType;
    }

    /** The Arrow C Data Interface format native writes without extension-type fallback. */
    public ArrowFormat arrowFormat() {
      return arrowFormat;
    }

    /** The Ladybug4j support class. */
    public TypeSupport support() {
      return support;
    }

    /** The change number that introduced the support class, for example {@code "07"}. */
    public String since() {
      return since;
    }
  }

  /**
   * Native {@code common::PhysicalTypeID}: {@code uint8} code, the fixed width of native {@code
   * PhysicalTypeUtils::getFixedTypeSize} ({@link #VARIABLE} where native has none), and the value
   * alignment Ladybug4j assumes (1: every reader uses unaligned access).
   */
  public enum PhysicalTypeId {
    //                      code  width      alignment
    ANY(                      0,  VARIABLE,  1),
    // Width 1 is the native and serialized value width; execution vectors bit-pack booleans (Arrow).
    BOOL(                     1,  1,         1),
    INT64(                    2,  8,         1),
    INT32(                    3,  4,         1),
    INT16(                    4,  2,         1),
    INT8(                     5,  1,         1),
    UINT64(                   6,  8,         1),
    UINT32(                   7,  4,         1),
    UINT16(                   8,  2,         1),
    UINT8(                    9,  1,         1),
    INT128(                  10,  16,        1),
    DOUBLE(                  11,  8,         1),
    FLOAT(                   12,  4,         1),
    INTERVAL(                13,  16,        1),
    INTERNAL_ID(             14,  16,        1),
    // EncodeException<T>::sizeInBytes(): sizeof(T) + sizeof(uint32_t), without struct padding.
    ALP_EXCEPTION_FLOAT(     15,  8,         1),
    ALP_EXCEPTION_DOUBLE(    16,  12,        1),
    UINT128(                 17,  16,        1),
    STRING(                  20,  VARIABLE,  1),
    // sizeof(string_t).
    JSON(                    21,  16,        1),
    LIST(                    22,  VARIABLE,  1),
    ARRAY(                   23,  VARIABLE,  1),
    STRUCT(                  24,  VARIABLE,  1),
    POINTER(                 25,  VARIABLE,  1);

    private final int nativeCode;
    private final int width;
    private final int alignment;

    PhysicalTypeId(int nativeCode, int width, int alignment) {
      this.nativeCode = nativeCode;
      this.width = width;
      this.alignment = alignment;
    }

    /** The native {@code uint8} code. */
    public int nativeCode() {
      return nativeCode;
    }

    /** The fixed value width in bytes, or {@link Types#VARIABLE}. */
    public int width() {
      return width;
    }

    /** The value alignment in bytes. */
    public int alignment() {
      return alignment;
    }
  }

  /** How an Arrow format string is completed at export time. */
  public enum ArrowFormatKind {
    /** The format string is complete. */
    FIXED,
    /** The format string is complete; child schemas follow. */
    NESTED,
    /** The format string is a prefix completed from extra type information. */
    PARAMETERIZED,
    /** Native cannot export the type to Arrow. */
    NOT_EXPORTABLE
  }

  /** The Arrow C Data Interface format strings native {@code ArrowConverter::setArrowFormat} writes. */
  public enum ArrowFormat {
    //                       format     kind
    NOT_EXPORTABLE(          "",        ArrowFormatKind.NOT_EXPORTABLE),
    BOOLEAN(                 "b",       ArrowFormatKind.FIXED),
    INT8(                    "c",       ArrowFormatKind.FIXED),
    INT16(                   "s",       ArrowFormatKind.FIXED),
    INT32(                   "i",       ArrowFormatKind.FIXED),
    INT64(                   "l",       ArrowFormatKind.FIXED),
    UINT8(                   "C",       ArrowFormatKind.FIXED),
    UINT16(                  "S",       ArrowFormatKind.FIXED),
    UINT32(                  "I",       ArrowFormatKind.FIXED),
    UINT64(                  "L",       ArrowFormatKind.FIXED),
    FLOAT(                   "f",       ArrowFormatKind.FIXED),
    DOUBLE(                  "g",       ArrowFormatKind.FIXED),
    DECIMAL128_38_0(         "d:38,0",  ArrowFormatKind.FIXED),
    // Completed as d:<precision>,<scale>.
    DECIMAL(                 "d:",      ArrowFormatKind.PARAMETERIZED),
    DATE_DAY(                "tdD",     ArrowFormatKind.FIXED),
    TIMESTAMP_SEC(           "tss:",    ArrowFormatKind.FIXED),
    TIMESTAMP_MILLI(         "tsm:",    ArrowFormatKind.FIXED),
    TIMESTAMP_MICRO(         "tsu:",    ArrowFormatKind.FIXED),
    TIMESTAMP_NANO(          "tsn:",    ArrowFormatKind.FIXED),
    TIMESTAMP_MICRO_UTC(     "tsu:UTC", ArrowFormatKind.FIXED),
    DURATION_MICRO(          "tDu",     ArrowFormatKind.FIXED),
    UUID(                    "w:16",    ArrowFormatKind.FIXED),
    UTF8(                    "u",       ArrowFormatKind.FIXED),
    BINARY(                  "z",       ArrowFormatKind.FIXED),
    LIST(                    "+l",      ArrowFormatKind.NESTED),
    // Completed as +w:<number of elements>.
    FIXED_SIZE_LIST(         "+w:",     ArrowFormatKind.PARAMETERIZED),
    MAP(                     "+m",      ArrowFormatKind.NESTED),
    STRUCT(                  "+s",      ArrowFormatKind.NESTED),
    // Dense union, completed with the field type ids 0,1,...
    UNION(                   "+ud:",    ArrowFormatKind.PARAMETERIZED);

    private final String format;
    private final ArrowFormatKind kind;

    ArrowFormat(String format, ArrowFormatKind kind) {
      this.format = format;
      this.kind = kind;
    }

    /** The format string, or its prefix for {@link ArrowFormatKind#PARAMETERIZED}. */
    public String format() {
      return format;
    }

    /** How the format string is completed. */
    public ArrowFormatKind kind() {
      return kind;
    }
  }

  /** Ladybug4j support classes of a logical type, each with its published status and scope. */
  public enum TypeSupport {
    //         status                       scope
    QUERY(     SupportStatus.IMPLEMENTED,   "bound, evaluated, and returned within the Q1 subset"),
    SCAN(      SupportStatus.PARTIAL,       "stored values decode into vectors; no expressions"),
    RESULT(    SupportStatus.PARTIAL,       "produced by literals and functions and returned; stored values are not read; no operation takes it as input"),
    CATALOG(   SupportStatus.PARTIAL,       "declared in catalog metadata; values are not read"),
    NONE(      SupportStatus.PLACEHOLDER,   "vocabulary and diagnostics only");

    private final SupportStatus status;
    private final String scope;

    TypeSupport(SupportStatus status, String scope) {
      this.status = status;
      this.scope = scope;
    }

    /** The published support status of the class. */
    public SupportStatus status() {
      return status;
    }

    /** The published scope sentence of the class. */
    public String scope() {
      return scope;
    }
  }
}
