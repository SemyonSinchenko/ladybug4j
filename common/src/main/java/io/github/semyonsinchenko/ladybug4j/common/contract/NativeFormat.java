package io.github.semyonsinchenko.ladybug4j.common.contract;

/**
 * The cross-cutting format facts of Ladybug {@code v0.22.1}, storage version 49, and Ladybug4j's
 * codec and index support, written as constants and tables. Human-owned: edits need a maintainer
 * update of {@code contract.sha256}. Native facts and their tag citations are recorded in {@code
 * fixtures/native-v49/provenance/contract-format-and-limits-native-facts.md}. Structure-specific offsets, record codes, and tags stay next to
 * their decoders.
 *
 * <p>Rules without a value, enforced by the decoders and their tests:
 *
 * <ul>
 *   <li>Page padding: the trailing bytes of a catalog or metadata section page are unverified zero
 *       or recycled padding and are never interpreted.
 *   <li>Polarity: a set {@link #NATIVE_NULL_MASK} bit means NULL, a set {@link #ARROW_VALIDITY} bit
 *       means valid. A native null mask is inverted exactly once, during decode.
 *   <li>Bit order: bit {@code i} of a bitmap is bit {@code i % 64} of little-endian 64-bit word
 *       {@code i / 64}, least-significant bit first ({@link #BITMAP_WORD_BYTES}).
 *   <li>Validity tail: the unused tail bits of a validity bitmap are zeroed before it is exposed.
 * </ul>
 */
public final class NativeFormat {

  /** The pinned native release tag. */
  public static final String NATIVE_TAG = "v0.22.1";

  /** Native {@code StorageVersionInfo::getStorageVersion()} of the pinned tag. */
  public static final long STORAGE_VERSION = 49L;

  /** Native {@code HEADER_FORMAT_VERSION_WITH_DATAFILE_NUM_PAGES}. */
  public static final int HEADER_FORMAT_VERSION = 2;

  /** Native {@code StorageVersionInfo::MAGIC_BYTES}: four ASCII bytes at the start of the header. */
  public static final String MAGIC = "LBUG";

  /** Native {@code LBUG_PAGE_SIZE} of the release build, in bytes. */
  public static final int PAGE_SIZE = 4096;

  /** Native {@code StorageConfig::NODE_GROUP_SIZE} of the release build, in rows. */
  public static final int NODE_GROUP_SIZE = 131072;

  /**
   * Native {@code StorageConfig::CHUNKED_NODE_GROUP_CAPACITY}, {@code min(2048, NODE_GROUP_SIZE)},
   * in rows. A format fact: equal to, but independent of, {@link Limits#DEFAULT_VECTOR_CAPACITY}.
   */
  public static final int CHUNKED_NODE_GROUP_CAPACITY = 2048;

  /** Native {@code INVALID_PAGE_IDX} ({@code UINT32_MAX}), carried as a two's-complement int. */
  public static final int INVALID_PAGE_IDX = -1;

  /**
   * Native {@code UINT64_MAX} sentinels ({@code INVALID_OID}, {@code INVALID_TABLE_ID}, {@code
   * INVALID_OFFSET}, {@code INVALID_TRANSACTION}), carried as a two's-complement long.
   */
  public static final long INVALID_ID = -1L;

  /** The supported operating system (Linux/POSIX). */
  public static final String OPERATING_SYSTEM = "Linux";

  /** The supported architecture. */
  public static final String ARCHITECTURE = "x86_64";

  /** Pointer width of the LP64 target, in bytes. */
  public static final int POINTER_BYTES = 8;

  /** Byte order of native files and of every execution and Arrow buffer. */
  public static final ByteOrderKind BYTE_ORDER = ByteOrderKind.LITTLE_ENDIAN;

  /** Polarity of a native {@code NullMask}. */
  public static final MaskPolarity NATIVE_NULL_MASK = MaskPolarity.SET_MEANS_NULL;

  /** Polarity of an Arrow validity bitmap and of every internal validity buffer. */
  public static final MaskPolarity ARROW_VALIDITY = MaskPolarity.SET_MEANS_VALID;

  /** Width of a bitmap word, in bytes; bits are least-significant first. */
  public static final int BITMAP_WORD_BYTES = 8;

  /** Value alignment every reader assumes, in bytes: all access is unaligned. */
  public static final int VALUE_ALIGNMENT = 1;

  /** Native {@code function::NULL_HASH} ({@code UINT64_MAX}). */
  public static final long HASH_NULL = -1L;

  /** The multiplier of native {@code murmurhash64}. */
  public static final long MURMUR64_MULTIPLIER = 0xd6e8feb86659fd93L;

  /** The multiplier of native {@code combineHashScalar} and {@code checksum}. */
  public static final long HASH_COMBINE_MULTIPLIER = 0xbf58476d1ce4e5b9L;

  private NativeFormat() {}

  /** A byte order. */
  public enum ByteOrderKind {
    LITTLE_ENDIAN,
    BIG_ENDIAN
  }

  /** What a set bit of a bitmap means. */
  public enum MaskPolarity {
    SET_MEANS_NULL,
    SET_MEANS_VALID
  }

  /**
   * Native {@code CompressionType}: {@code uint8} code (the constant name is the native name), the
   * Ladybug4j codec support, and the change that introduced that support.
   */
  public enum CompressionType {
    //                     code  support                      since
    UNCOMPRESSED(            0,  CodecSupport.DECODED,        "07"),
    INTEGER_BITPACKING(      1,  CodecSupport.DECODED,        "07"),
    BOOLEAN_BITPACKING(      2,  CodecSupport.DECODED,        "07"),
    CONSTANT(                3,  CodecSupport.DECODED,        "07"),
    ALP(                     4,  CodecSupport.DECODED,        "122");

    private final int nativeCode;
    private final CodecSupport support;
    private final String since;

    CompressionType(int nativeCode, CodecSupport support, String since) {
      this.nativeCode = nativeCode;
      this.support = support;
      this.since = since;
    }

    /** The native {@code uint8} code. */
    public int nativeCode() {
      return nativeCode;
    }

    /** The Ladybug4j support class. */
    public CodecSupport support() {
      return support;
    }

    /** The change number that introduced the support class, for example {@code "07"}. */
    public String since() {
      return since;
    }
  }

  /** Ladybug4j support classes of a codec, each with its published status and scope. */
  public enum CodecSupport {
    //              status                       scope
    DECODED(        SupportStatus.IMPLEMENTED,   "segment pages decode into vectors"),
    METADATA_ONLY(  SupportStatus.PLACEHOLDER,   "segment metadata decodes; pages are rejected before any read");

    private final SupportStatus status;
    private final String scope;

    CodecSupport(SupportStatus status, String scope) {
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

  /** The published compatibility levels of {@code openspec/README.md}. */
  public enum CapabilityLevel {
    //        published name
    F0(       "F0"),
    W0(       "W0"),
    F1(       "F1"),
    I0(       "I0"),
    F2_HASH(  "F2-HASH"),
    F2_ART(   "F2-ART"),
    Q1(       "Q1"),
    A0(       "A0");

    private final String publishedName;

    CapabilityLevel(String publishedName) {
      this.publishedName = publishedName;
    }

    /** The name reports, diagnostics, and the support matrix print. */
    public String publishedName() {
      return publishedName;
    }
  }

  /**
   * The builtin native index types: the native type name, the byte width of the serialized storage
   * info, and the capability level that gates a native read.
   */
  public enum IndexType {
    //      type name  storage-info bytes  capability
    HASH(   "HASH",    8,                  CapabilityLevel.F2_HASH),
    ART(    "ART",     16,                 CapabilityLevel.F2_ART);

    private final String typeName;
    private final int storageInfoBytes;
    private final CapabilityLevel capability;

    IndexType(String typeName, int storageInfoBytes, CapabilityLevel capability) {
      this.typeName = typeName;
      this.storageInfoBytes = storageInfoBytes;
      this.capability = capability;
    }

    /** The native index type name of the catalog entry. */
    public String typeName() {
      return typeName;
    }

    /** The byte width of the serialized native storage info. */
    public int storageInfoBytes() {
      return storageInfoBytes;
    }

    /** The capability level that gates a native read of this type. */
    public CapabilityLevel capability() {
      return capability;
    }
  }

  /** Native {@code IndexConstraintType}. */
  public enum IndexConstraintType {
    //                      code
    PRIMARY(                  0),
    SECONDARY_NON_UNIQUE(     1);

    private final int nativeCode;

    IndexConstraintType(int nativeCode) {
      this.nativeCode = nativeCode;
    }

    /** The native {@code uint8} code. */
    public int nativeCode() {
      return nativeCode;
    }
  }

  /** Native {@code IndexDefinitionType}: an engine builtin or an extension-owned index. */
  public enum IndexDefinitionType {
    //           code
    BUILTIN(       0),
    EXTENSION(     1);

    private final int nativeCode;

    IndexDefinitionType(int nativeCode) {
      this.nativeCode = nativeCode;
    }

    /** The native {@code uint8} code. */
    public int nativeCode() {
      return nativeCode;
    }
  }

  /** The logical types Ladybug4j accepts as index keys. */
  public enum IndexKeyType {
    //       logical type
    INT64(   Types.LogicalTypeId.INT64),
    DATE(    Types.LogicalTypeId.DATE),
    STRING(  Types.LogicalTypeId.STRING);

    private final Types.LogicalTypeId logicalType;

    IndexKeyType(Types.LogicalTypeId logicalType) {
      this.logicalType = logicalType;
    }

    /** The logical type of the key column. */
    public Types.LogicalTypeId logicalType() {
      return logicalType;
    }
  }
}
