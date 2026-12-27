package io.github.semyonsinchenko.ladybug4j.storage.wal;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatReader;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.SerializedLogicalType;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.CapabilityLevel;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.LogicalTypeUtils;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Decodes validated record payloads into the sealed {@link WalRecord} variants. The decoder reads
 * directly from one bounded frame region, so mandatory fields and value-vector envelopes are
 * validated without materializing the whole payload. Primitive values are materialized only while
 * the payload remains under the inspection cap; larger valid vectors become typed opaque
 * descriptors after their complete outer grammar has been walked.
 *
 * <p>Native enumeration codes (table type, rel direction, catalog entry type) are carried raw: the
 * pinned native deserializer never validates them, so neither does W0. Catalog, index, and
 * alter-table bodies stay opaque. Every decoded body is followed by the owner-catalog trailer,
 * checked exactly as {@code WALRecord::deserialize} checks it; every field a {@code v0.22.1} writer
 * emits is mandatory, so a body that ends early is malformed rather than read with native's
 * pre-0.22 defaults.
 */
final class WalPayloadDecoder {

  /** Native {@code TableType} codes ({@code src/include/common/enums/table_type.h}). */
  static final int TABLE_TYPE_UNKNOWN = 0;

  static final int TABLE_TYPE_NODE = 1;
  static final int TABLE_TYPE_REL = 2;
  static final int TABLE_TYPE_FOREIGN = 5;

  /** Native {@code RelDataDirection} codes. */
  static final int DIRECTION_FWD = 0;

  static final int DIRECTION_BWD = 1;
  static final int DIRECTION_INVALID = 255;

  /** The native single-vector capacity bounds one decoded vector's value count. */
  static final int MAX_DECODED_VALUES = 2048;

  /** Bound on declared vector counts per insertion record before allocation. */
  static final int MAX_DECODED_VECTORS = 4096;

  /** Bound on one materialized serialized string. */
  static final int MAX_STRING_BYTES = 64 * 1024;

  private static final int MAX_LOGICAL_TYPE_DEPTH = 32;
  private static final int MAX_STRUCT_FIELDS = 2048;
  private static final int MAX_VALUE_CHILDREN = 8192;

  private WalPayloadDecoder() {}

  /** One decoded record and the owner-catalog trailer that follows its body. */
  record Decoded(WalRecord record, WalInspector.OwnerCatalogTrailer trailer) {}

  /**
   * A record that native {@code v0.22.1} refuses ({@code WALRecord::deserialize} trailer checks) or
   * that W0 cannot scope (an attached-catalog record with an opaque body), with its stable code.
   */
  static final class RecordFault extends FormatException {

    /** The stable diagnostic codes; {@link #unsupported} separates valid out-of-scope content. */
    enum Kind {
      OWNER_TRAILER_OVERFLOW(false),
      OWNER_TRAILER_NUL_BYTE(false),
      OWNER_TRAILER_TRAILING_BYTES(false),
      UNSUPPORTED_ATTACHED_CATALOG(true);

      private final boolean unsupported;

      Kind(boolean unsupported) {
        this.unsupported = unsupported;
      }

      /** Whether the record is valid native content outside W0 rather than a corrupt record. */
      boolean unsupported() {
        return unsupported;
      }
    }

    private final Kind kind;

    RecordFault(Kind kind, String message) {
      super(message);
      this.kind = kind;
    }

    Kind kind() {
      return kind;
    }
  }

  /** Decodes one validated frame and its owner-catalog trailer without copying the payload. */
  static Decoded decode(WalFrame frame, WalInput input, boolean decodePrimitiveValues) {
    InputPayloadReader reader =
        new InputPayloadReader(input, frame.payloadStart() + 1, frame.payloadEnd());
    WalRecord record = decodeBody(frame, input, reader, decodePrimitiveValues);
    if (hasWholeOpaqueBody(record)) {
      return new Decoded(
          record, WalInspector.OwnerCatalogTrailer.mainCatalog(opaqueBodyEnd(frame)));
    }
    return new Decoded(record, readOwnerTrailer(frame, reader));
  }

  private static WalRecord decodeBody(
      WalFrame frame, WalInput input, PayloadReader reader, boolean decodePrimitiveValues) {
    WalRecordType type = frame.type().orElseThrow();
    long bodyStart = frame.payloadStart() + 1;
    return switch (type) {
      case BEGIN_TRANSACTION_RECORD -> new WalRecord.BeginTransaction(frame);
      case COMMIT_RECORD -> new WalRecord.Commit(frame);
      case CHECKPOINT_RECORD -> new WalRecord.Checkpoint(frame, reader.readU64());
      case COPY_TABLE_RECORD -> new WalRecord.CopyTable(frame, reader.readU64());
      case CREATE_CATALOG_ENTRY_RECORD ->
          new WalRecord.CreateCatalogEntry(
              frame, bodyStart, requireMainCatalogOpaqueTrailer(frame, input));
      case CREATE_INDEX_RECORD ->
          new WalRecord.CreateIndex(
              frame, bodyStart, requireMainCatalogOpaqueTrailer(frame, input));
      case DROP_CATALOG_ENTRY_RECORD ->
          new WalRecord.DropCatalogEntry(frame, reader.readU64(), reader.readU8());
      case ALTER_TABLE_ENTRY_RECORD ->
          new WalRecord.AlterTableEntry(
              frame, bodyStart, requireMainCatalogOpaqueTrailer(frame, input));
      case UPDATE_SEQUENCE_RECORD ->
          new WalRecord.UpdateSequence(frame, reader.readU64(), reader.readU64());
      case UPDATE_SEQUENCE_NAMED_RECORD ->
          new WalRecord.UpdateSequenceNamed(
              frame, reader.readU64(), reader.readU64(), reader.readString(MAX_STRING_BYTES));
      case TABLE_INSERTION_RECORD -> decodeTableInsertion(frame, reader, decodePrimitiveValues);
      case NODE_DELETION_RECORD ->
          new WalRecord.NodeDeletion(
              frame,
              reader.readU64(),
              reader.readU64(),
              decodeVector(reader, decodePrimitiveValues));
      case NODE_UPDATE_RECORD ->
          new WalRecord.NodeUpdate(
              frame,
              reader.readU64(),
              (int) reader.readU32(),
              reader.readU64(),
              decodeVector(reader, decodePrimitiveValues));
      case REL_DELETION_RECORD ->
          new WalRecord.RelDeletion(
              frame,
              reader.readU64(),
              decodeVector(reader, decodePrimitiveValues),
              decodeVector(reader, decodePrimitiveValues),
              decodeVector(reader, decodePrimitiveValues));
      case REL_DETACH_DELETE_RECORD ->
          new WalRecord.RelDetachDelete(
              frame,
              reader.readU64(),
              reader.readU8(),
              decodeVector(reader, decodePrimitiveValues));
      case REL_UPDATE_RECORD ->
          new WalRecord.RelUpdate(
              frame,
              reader.readU64(),
              (int) reader.readU32(),
              decodeVector(reader, decodePrimitiveValues),
              decodeVector(reader, decodePrimitiveValues),
              decodeVector(reader, decodePrimitiveValues),
              decodeVector(reader, decodePrimitiveValues));
      case LOAD_EXTENSION_RECORD ->
          new WalRecord.LoadExtension(frame, reader.readString(MAX_STRING_BYTES));
    };
  }

  private static boolean hasWholeOpaqueBody(WalRecord record) {
    return record instanceof WalRecord.CreateCatalogEntry
        || record instanceof WalRecord.CreateIndex
        || record instanceof WalRecord.AlterTableEntry;
  }

  private static long opaqueBodyEnd(WalFrame frame) {
    return frame.payloadEnd() - WalInspector.OwnerCatalogTrailer.LENGTH_BYTES;
  }

  /**
   * Returns where an opaque body ends. W0 cannot walk the body, so the frame's last eight bytes
   * decide (design Decision 6): all zero is the main catalog's empty-name trailer, because a
   * non-empty name cannot end in eight zero bytes when native rejects NUL in names. Any other
   * ending belongs to an attached catalog, which is outside W0.
   */
  private static long requireMainCatalogOpaqueTrailer(WalFrame frame, WalInput input) {
    WalRecordType type = frame.type().orElseThrow();
    if (frame.payloadLength() < 1 + WalInspector.OwnerCatalogTrailer.LENGTH_BYTES) {
      throw new FormatException(
          "record "
              + type
              + " payload of "
              + frame.payloadLength()
              + " byte(s) cannot hold a body and the owner-catalog trailer");
    }
    long bodyEnd = opaqueBodyEnd(frame);
    byte[] trailer = input.read(bodyEnd, WalInspector.OwnerCatalogTrailer.LENGTH_BYTES);
    for (byte b : trailer) {
      if (b != 0) {
        throw new RecordFault(
            RecordFault.Kind.UNSUPPORTED_ATTACHED_CATALOG,
            "record "
                + type
                + " at offset "
                + frame.startOffset()
                + " does not end in the main catalog's empty owner-catalog trailer; its opaque"
                + " body belongs to an attached catalog, which "
                + CapabilityLevel.W0.publishedName()
                + " does not inspect");
      }
    }
    return bodyEnd;
  }

  /** Reads the trailer after a decoded body exactly as {@code WALRecord::deserialize} checks it. */
  private static WalInspector.OwnerCatalogTrailer readOwnerTrailer(
      WalFrame frame, InputPayloadReader reader) {
    long bodyEnd = reader.offset();
    long remaining = reader.remaining();
    if (remaining == 0) {
      return WalInspector.OwnerCatalogTrailer.absent(bodyEnd);
    }
    if (remaining < WalInspector.OwnerCatalogTrailer.LENGTH_BYTES) {
      throw trailerOverflow(frame, remaining, -1);
    }
    long declared = reader.readU64();
    if (Long.compareUnsigned(declared, reader.remaining()) > 0) {
      throw trailerOverflow(frame, remaining, declared);
    }
    if (declared == 0) {
      requireNoTrailingBytes(frame, reader);
      return WalInspector.OwnerCatalogTrailer.mainCatalog(bodyEnd);
    }
    if (declared > MAX_STRING_BYTES) {
      throw new FormatException(
          "owner catalog name of "
              + declared
              + " bytes in the record at offset "
              + frame.startOffset()
              + " exceeds the inspection cap");
    }
    byte[] name = new byte[(int) declared];
    reader.readBytes(name);
    for (byte b : name) {
      if (b == 0) {
        throw new RecordFault(
            RecordFault.Kind.OWNER_TRAILER_NUL_BYTE,
            "owner catalog name of the record at offset "
                + frame.startOffset()
                + " contains a zero byte");
      }
    }
    requireNoTrailingBytes(frame, reader);
    return new WalInspector.OwnerCatalogTrailer(bodyEnd, true, utf8(name, "owner catalog name"));
  }

  private static RecordFault trailerOverflow(WalFrame frame, long remaining, long declared) {
    return new RecordFault(
        RecordFault.Kind.OWNER_TRAILER_OVERFLOW,
        "owner catalog trailer of the record at offset "
            + frame.startOffset()
            + (declared < 0 && remaining < WalInspector.OwnerCatalogTrailer.LENGTH_BYTES
                ? " has only " + remaining + " byte(s) for its 8-byte length"
                : " declares a "
                    + Long.toUnsignedString(declared)
                    + "-byte name beyond the "
                    + (remaining - WalInspector.OwnerCatalogTrailer.LENGTH_BYTES)
                    + " byte(s) left in the frame"));
  }

  private static void requireNoTrailingBytes(WalFrame frame, InputPayloadReader reader) {
    if (reader.remaining() != 0) {
      throw new RecordFault(
          RecordFault.Kind.OWNER_TRAILER_TRAILING_BYTES,
          reader.remaining()
              + " byte(s) follow the owner catalog name of the record at offset "
              + frame.startOffset());
    }
  }

  private static WalRecord.TableInsertion decodeTableInsertion(
      WalFrame frame, PayloadReader reader, boolean decodePrimitiveValues) {
    long tableId = reader.readU64();
    int tableTypeCode = reader.readU8();
    long numRows = reader.readU64();
    long numVectors = reader.readU32();
    if (numVectors > MAX_DECODED_VECTORS) {
      throw new FormatException(
          "table insertion declares " + numVectors + " vectors beyond the decode cap");
    }
    List<SerializedValueVector> vectors = new ArrayList<>((int) numVectors);
    for (long i = 0; i < numVectors; i++) {
      vectors.add(decodeVector(reader, decodePrimitiveValues));
    }
    return new WalRecord.TableInsertion(frame, tableId, tableTypeCode, numRows, vectors);
  }

  /** Test-side array entry point for one serialized vector. */
  static SerializedValueVector vectorAt(FormatReader reader, long base, long payloadEnd) {
    return decodeVector(new ArrayPayloadReader(reader, base, payloadEnd), true);
  }

  /** Decodes or grammar-walks one complete serialized value vector. */
  private static SerializedValueVector decodeVector(
      PayloadReader reader, boolean decodePrimitiveValues) {
    SerializedLogicalType logicalType = decodeLogicalType(reader, 0);
    long valueRegionStart = reader.offset();
    long numValues = reader.readU64();
    if (numValues < 0 || numValues > MAX_DECODED_VALUES) {
      throw new FormatException(
          "serialized vector declares "
              + Long.toUnsignedString(numValues)
              + " values beyond the decode cap");
    }
    boolean[] nullFlags = new boolean[(int) numValues];
    for (int i = 0; i < numValues; i++) {
      nullFlags[i] = reader.readBool();
    }
    boolean decoded = decodePrimitiveValues && logicalType.decodableValueBody();
    List<SerializedValueVector.SerializedValue> values =
        decoded ? new ArrayList<>((int) numValues) : List.of();
    for (int i = 0; i < numValues; i++) {
      if (decoded) {
        values.add(decodeValue(reader, logicalType, nullFlags[i]));
      } else {
        skipValue(reader, logicalType.physicalCode(), nullFlags[i], 0);
      }
    }
    return new SerializedValueVector(
        logicalType, numValues, nullFlags, values, valueRegionStart, reader.offset(), decoded);
  }

  private static SerializedValueVector.SerializedValue decodeValue(
      PayloadReader reader, SerializedLogicalType vectorType, boolean expectedNull) {
    SerializedLogicalType valueType = decodeLogicalType(reader, 0);
    boolean isNull = reader.readBool();
    requireMatchingValidity(expectedNull, isNull);
    long childrenSize = reader.readU32();
    if (childrenSize != 0) {
      throw new FormatException(
          "serialized scalar value declares "
              + childrenSize
              + " children; nested value bodies are outside the "
              + CapabilityLevel.W0.publishedName()
              + " decode scope");
    }
    if (valueType.physicalCode() != vectorType.physicalCode()) {
      throw new FormatException(
          "serialized value physical type "
              + valueType.physicalCode()
              + " differs from the vector's "
              + vectorType.physicalCode());
    }
    return new SerializedValueVector.SerializedValue(
        valueType, isNull, readPrimitive(reader, valueType));
  }

  private static void skipValue(
      PayloadReader reader, int expectedPhysicalCode, Boolean expectedNull, int depth) {
    if (depth > MAX_LOGICAL_TYPE_DEPTH) {
      throw new FormatException(
          "serialized value nesting exceeds the "
              + CapabilityLevel.W0.publishedName()
              + " depth cap");
    }
    SerializedLogicalType valueType = decodeLogicalType(reader, depth);
    boolean isNull = reader.readBool();
    if (expectedNull != null) {
      requireMatchingValidity(expectedNull, isNull);
    }
    long childrenSize = reader.readU32();
    if (childrenSize > MAX_VALUE_CHILDREN) {
      throw new FormatException(
          "serialized value declares "
              + childrenSize
              + " children beyond the "
              + CapabilityLevel.W0.publishedName()
              + " cap");
    }
    int physicalCode = valueType.physicalCode();
    if (expectedPhysicalCode >= 0 && physicalCode != expectedPhysicalCode) {
      throw new FormatException(
          "serialized value physical type "
              + physicalCode
              + " differs from the vector's "
              + expectedPhysicalCode);
    }
    PhysicalTypeId physical = LogicalTypeUtils.physicalOrNull(physicalCode);
    if (physical == null) {
      throw new FormatException("physical type " + physicalCode + " has no v0.22.1 value grammar");
    }
    switch (physical) {
      case BOOL,
          INT8,
          UINT8,
          INT16,
          UINT16,
          INT32,
          UINT32,
          FLOAT,
          INT64,
          UINT64,
          DOUBLE,
          INT128,
          INTERVAL,
          INTERNAL_ID,
          UINT128 -> {
        if (childrenSize != 0) {
          throw new FormatException(
              "fixed-width serialized value declares " + childrenSize + " children");
        }
        reader.skip(physical.width());
      }
      case STRING, JSON -> {
        if (childrenSize != 0) {
          throw new FormatException("serialized string value declares child values");
        }
        reader.skipLengthPrefixedBytes();
      }
      case LIST, ARRAY, STRUCT -> {
        for (long i = 0; i < childrenSize; i++) {
          skipValue(reader, -1, null, depth + 1);
        }
      }
      case ANY -> {
        if (!isNull || childrenSize != 0) {
          throw new FormatException("ANY serialized value must be null and childless");
        }
      }
      case ALP_EXCEPTION_FLOAT, ALP_EXCEPTION_DOUBLE, POINTER ->
          throw new FormatException(
              "physical type " + physicalCode + " has no v0.22.1 value grammar");
    }
  }

  private static void requireMatchingValidity(boolean vectorNull, boolean valueNull) {
    if (vectorNull != valueNull) {
      throw new FormatException(
          "serialized vector null flag "
              + vectorNull
              + " differs from the repeated value flag "
              + valueNull);
    }
  }

  private static SerializedLogicalType decodeLogicalType(PayloadReader reader, int depth) {
    if (depth > MAX_LOGICAL_TYPE_DEPTH) {
      throw new FormatException(
          "serialized logical type nesting exceeds the "
              + CapabilityLevel.W0.publishedName()
              + " depth cap");
    }
    int logicalCode = reader.readU8();
    int physicalCode = reader.readU8();
    int categoryCode = reader.readU8();
    SerializedLogicalType logicalType =
        new SerializedLogicalType(logicalCode, physicalCode, categoryCode);
    if (!SerializedLogicalType.isKnownLogicalCode(logicalCode)) {
      throw new FormatException("logical type " + logicalCode + " is not defined by v0.22.1");
    }
    if (categoryCode == SerializedLogicalType.CATEGORY_UDT) {
      reader.skipString(MAX_STRING_BYTES);
      return logicalType;
    }
    if (categoryCode != SerializedLogicalType.CATEGORY_INTERNAL) {
      throw new FormatException("unknown serialized type category " + categoryCode);
    }
    PhysicalTypeId physical = LogicalTypeUtils.physicalOrNull(physicalCode);
    if (physical == null) {
      throw new FormatException("physical type " + physicalCode + " is not defined by v0.22.1");
    }
    switch (physical) {
      case LIST -> decodeLogicalType(reader, depth + 1);
      case ARRAY -> {
        decodeLogicalType(reader, depth + 1);
        reader.readU64();
      }
      case STRUCT -> {
        long fields = reader.readU64();
        if (fields < 0 || fields > MAX_STRUCT_FIELDS) {
          throw new FormatException(
              "serialized struct declares "
                  + Long.toUnsignedString(fields)
                  + " fields beyond the "
                  + CapabilityLevel.W0.publishedName()
                  + " cap");
        }
        for (long i = 0; i < fields; i++) {
          reader.skipString(MAX_STRING_BYTES);
          decodeLogicalType(reader, depth + 1);
        }
      }
      case ANY,
          BOOL,
          INT64,
          INT32,
          INT16,
          INT8,
          UINT64,
          UINT32,
          UINT16,
          UINT8,
          INT128,
          DOUBLE,
          FLOAT,
          INTERVAL,
          INTERNAL_ID,
          ALP_EXCEPTION_FLOAT,
          ALP_EXCEPTION_DOUBLE,
          UINT128,
          STRING,
          JSON,
          POINTER -> {
        if (logicalCode == LogicalTypeId.DECIMAL.nativeCode()) {
          reader.readU32();
          reader.readU32();
        }
      }
    }
    return logicalType;
  }

  private static Object readPrimitive(PayloadReader reader, SerializedLogicalType valueType) {
    PhysicalTypeId physical = LogicalTypeUtils.physicalOrNull(valueType.physicalCode());
    if (physical == null) {
      throw noValueDecoding(valueType);
    }
    return switch (physical) {
      case BOOL -> reader.readBool();
      case INT8 -> reader.readI8();
      case INT16 -> reader.readI16();
      case INT32 -> reader.readI32();
      case INT64 -> reader.readI64();
      case UINT8 -> reader.readU8();
      case UINT16 -> reader.readU16();
      case UINT32 -> reader.readU32();
      case UINT64 -> reader.readU64();
      case FLOAT -> reader.readF32();
      case DOUBLE -> reader.readF64();
      case STRING -> reader.readString(MAX_STRING_BYTES);
      case ANY,
          INT128,
          INTERVAL,
          INTERNAL_ID,
          ALP_EXCEPTION_FLOAT,
          ALP_EXCEPTION_DOUBLE,
          UINT128,
          JSON,
          LIST,
          ARRAY,
          STRUCT,
          POINTER ->
          throw noValueDecoding(valueType);
    };
  }

  private static String utf8(byte[] bytes, String what) {
    try {
      return StandardCharsets.UTF_8
          .newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(bytes))
          .toString();
    } catch (CharacterCodingException e) {
      throw new FormatException(what + " is not well-formed UTF-8", e);
    }
  }

  private static FormatException noValueDecoding(SerializedLogicalType valueType) {
    return new FormatException(
        "physical type "
            + valueType.physicalCode()
            + " has no "
            + CapabilityLevel.W0.publishedName()
            + " value decoding");
  }

  private interface PayloadReader {
    long offset();

    long remaining();

    int readU8();

    int readI8();

    short readI16();

    int readU16();

    int readI32();

    long readU32();

    long readI64();

    long readU64();

    float readF32();

    double readF64();

    boolean readBool();

    String readString(int maxBytes);

    void skipString(int maxBytes);

    void skipLengthPrefixedBytes();

    void skip(long count);
  }

  private static final class ArrayPayloadReader implements PayloadReader {
    private final FormatReader reader;
    private final long base;
    private final long end;

    ArrayPayloadReader(FormatReader reader, long base, long end) {
      this.reader = reader;
      this.base = base;
      this.end = end;
    }

    @Override
    public long offset() {
      return base + reader.position();
    }

    @Override
    public long remaining() {
      return reader.remaining();
    }

    @Override
    public int readU8() {
      return reader.readU8();
    }

    @Override
    public int readI8() {
      return reader.readI8();
    }

    @Override
    public short readI16() {
      return reader.readI16();
    }

    @Override
    public int readU16() {
      return reader.readU16();
    }

    @Override
    public int readI32() {
      return reader.readI32();
    }

    @Override
    public long readU32() {
      return reader.readU32();
    }

    @Override
    public long readI64() {
      return reader.readI64();
    }

    @Override
    public long readU64() {
      return reader.readU64();
    }

    @Override
    public float readF32() {
      return reader.readF32Bits();
    }

    @Override
    public double readF64() {
      return reader.readF64Bits();
    }

    @Override
    public boolean readBool() {
      return reader.readBool();
    }

    @Override
    public String readString(int maxBytes) {
      return reader.readString(maxBytes);
    }

    @Override
    public void skipString(int maxBytes) {
      long length = readBoundedLength(maxBytes, "serialized type string");
      skip(length);
    }

    @Override
    public void skipLengthPrefixedBytes() {
      long length = readBoundedLength(reader.remaining(), "serialized string");
      skip(length);
    }

    private long readBoundedLength(long maximum, String what) {
      long length = readU64();
      if (length < 0 || length > maximum || length > remaining()) {
        throw new FormatException(
            what + " length " + Long.toUnsignedString(length) + " exceeds its bounded region");
      }
      return length;
    }

    @Override
    public void skip(long count) {
      if (count < 0 || count > Integer.MAX_VALUE || count > reader.remaining()) {
        throw new FormatException("skip of " + count + " bytes exceeds the payload region");
      }
      reader.skip((int) count);
      if (offset() > end) {
        throw new FormatException("payload reader moved beyond its bounded region");
      }
    }
  }

  private static final class InputPayloadReader implements PayloadReader {
    private final WalInput input;
    private final long end;
    private final byte[] scratch = new byte[8];
    private long position;

    InputPayloadReader(WalInput input, long start, long end) {
      this.input = input;
      this.position = start;
      this.end = end;
    }

    @Override
    public long offset() {
      return position;
    }

    @Override
    public long remaining() {
      return end - position;
    }

    @Override
    public int readU8() {
      readScratch(1);
      return scratch[0] & 0xFF;
    }

    @Override
    public int readI8() {
      readScratch(1);
      return scratch[0];
    }

    @Override
    public short readI16() {
      readScratch(2);
      return (short) ((scratch[0] & 0xFF) | ((scratch[1] & 0xFF) << 8));
    }

    @Override
    public int readU16() {
      return readI16() & 0xFFFF;
    }

    @Override
    public int readI32() {
      readScratch(4);
      return (scratch[0] & 0xFF)
          | ((scratch[1] & 0xFF) << 8)
          | ((scratch[2] & 0xFF) << 16)
          | ((scratch[3] & 0xFF) << 24);
    }

    @Override
    public long readU32() {
      return readI32() & 0xFFFFFFFFL;
    }

    @Override
    public long readI64() {
      readScratch(8);
      long value = 0;
      for (int i = 7; i >= 0; i--) {
        value = (value << 8) | (scratch[i] & 0xFFL);
      }
      return value;
    }

    @Override
    public long readU64() {
      return readI64();
    }

    @Override
    public float readF32() {
      return Float.intBitsToFloat(readI32());
    }

    @Override
    public double readF64() {
      return Double.longBitsToDouble(readI64());
    }

    @Override
    public boolean readBool() {
      int value = readU8();
      if (value == 0) {
        return false;
      }
      if (value == 1) {
        return true;
      }
      throw new FormatException("invalid bool byte " + value + " at offset " + (position - 1));
    }

    @Override
    public String readString(int maxBytes) {
      long length = readBoundedLength(maxBytes, "string");
      byte[] bytes = new byte[(int) length];
      readBytes(bytes);
      return utf8(bytes, "string value");
    }

    /** Fills {@code dest}; the caller has bounded its length against {@link #remaining}. */
    void readBytes(byte[] dest) {
      if (dest.length > remaining()) {
        throw new FormatException(
            "truncated payload: needs "
                + dest.length
                + " bytes but only "
                + remaining()
                + " remain");
      }
      input.read(position, dest, 0, dest.length);
      position += dest.length;
    }

    @Override
    public void skipString(int maxBytes) {
      skip(readBoundedLength(maxBytes, "serialized type string"));
    }

    @Override
    public void skipLengthPrefixedBytes() {
      skip(readBoundedLength(remaining(), "serialized string"));
    }

    private long readBoundedLength(long maximum, String what) {
      long length = readU64();
      if (length < 0 || length > maximum || length > remaining()) {
        throw new FormatException(
            what + " length " + Long.toUnsignedString(length) + " exceeds its bounded region");
      }
      return length;
    }

    @Override
    public void skip(long count) {
      if (count < 0 || count > remaining()) {
        throw new FormatException("skip of " + count + " bytes exceeds the payload region");
      }
      position += count;
    }

    private void readScratch(int bytes) {
      if (bytes > remaining()) {
        throw new FormatException(
            "truncated payload: needs " + bytes + " bytes but only " + remaining() + " remain");
      }
      input.read(position, scratch, 0, bytes);
      position += bytes;
    }
  }
}
