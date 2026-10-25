package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.catalog.Catalog;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntryId;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntryTags;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogNames;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSet;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogVersion;
import io.github.semyonsinchenko.ladybug4j.catalog.ExtensionTypes;
import io.github.semyonsinchenko.ladybug4j.catalog.LogicalTypeFrame;
import io.github.semyonsinchenko.ladybug4j.catalog.NestedTypes;
import io.github.semyonsinchenko.ladybug4j.catalog.ParsedExpression;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.SerializedLogicalType;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Decodes the catalog page range of a validated version-47 database into an immutable {@link
 * Catalog} snapshot. The section is exactly ten consecutive native catalog sets (tables, sequences,
 * functions, types, indexes, macros, internal tables, internal sequences, internal functions,
 * graphs), each a next-OID value, a bounded entry count, and exactly that many entries; entry
 * dispatch follows the fixture-established {@link CatalogEntryTags}. Decode is two-phase per the
 * stage design: structural decode, then reference and invariant validation, then publication of the
 * snapshot - any failure leaves no partial snapshot behind and closes the reader.
 *
 * <p>Validated invariants: set order and counts consume the section exactly (only zero page padding
 * may follow), entry and next-OID values respect the internal-set boundary 2^63, every entry OID
 * precedes its set's next-OID watermark, property and column identifiers are dense and in-range,
 * entry names and per-entry property names are duplicate-free under native case-insensitive
 * comparison ({@link CatalogNames}), every relationship-group inner info resolves to a node-table
 * entry of the same snapshot, and every on-disk tag is one the version-47 writer can emit. Unknown,
 * never-serialized, and dummy tags fail with offset-bearing diagnostics.
 *
 * <p>Lifetime: one decode run ({@code EXECUTION_GLOBAL}); the snapshot outlives it as immutable
 * heap metadata ({@code IMMUTABLE_PLAN}) and holds no buffers, leases, or segments.
 */
public final class CatalogReader {

  /** Maximum encoded length of one catalog string (name, comment, storage, keys). */
  public static final int MAX_STRING_BYTES = 1 << 20;

  /** Maximum entries of one set, bounding allocation before any entry decode. */
  public static final long MAX_ENTRIES_PER_SET = 1 << 20;

  /** Maximum properties of one table entry. */
  public static final long MAX_PROPERTIES = 1 << 16;

  /** Maximum inner relationship infos of one rel-group entry. */
  public static final long MAX_REL_INFOS = 1 << 16;

  /** Maximum aux-buffer bytes of one index entry, retained but never interpreted. */
  public static final int MAX_INDEX_AUX_BYTES = 1 << 20;

  /** Maximum default arguments or optional arguments of one expression or macro frame. */
  public static final long MAX_ARGUMENTS = 1 << 12;

  /** Maximum case alternatives of one case expression frame. */
  public static final long MAX_CASE_ALTERNATIVES = 1 << 12;

  private static final int EXPRESSION_LITERAL = 70;
  private static final int EXPRESSION_VARIABLE = 90;
  private static final int EXPRESSION_PROPERTY = 60;
  private static final int EXPRESSION_FUNCTION = 110;
  private static final int EXPRESSION_CASE_ELSE = 200;
  private static final int EXPRESSION_PARAMETER = 100;

  /** Smallest encoded expression frame: type byte plus three uint64-length-prefixed fields. */
  private static final int MIN_EXPRESSION_BYTES = 25;

  private static final int EXPRESSION_SUBQUERY = 190;

  private static final int TYPE_CATEGORY_INTERNAL = 0;
  private static final int TYPE_CATEGORY_UDT = 1;
  private static final int PHYSICAL_LIST = 22;
  private static final int PHYSICAL_ARRAY = 23;
  private static final int PHYSICAL_STRUCT = 24;
  private static final int LOGICAL_DECIMAL = 41;

  private CatalogReader() {}

  /**
   * Decodes and validates the catalog section of {@code file} declared by {@code header}. The
   * caller must have validated the header (storage version 47, ranges inside file geometry) as the
   * F0 prerequisite; this reader never touches a data page.
   */
  public static Catalog read(PageFile file, DatabaseHeader header) {
    try (PageRangeReader reader = PageRangeReader.open(file, header.catalogPageRange())) {
      return decode(reader);
    }
  }

  /**
   * Decodes the catalog like {@link #read} and pairs it with its durable {@link CatalogVersion}:
   * the header database ID and the SHA-256 of exactly {@link Catalog#consumedBytes()} section
   * bytes. The unverified page padding after the consumed bytes never contributes to the identity.
   */
  public static CatalogSnapshot readSnapshot(PageFile file, DatabaseHeader header) {
    MessageDigest digest;
    try {
      digest = MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("the JDK must provide SHA-256", e);
    }
    try (PageRangeReader reader = PageRangeReader.open(file, header.catalogPageRange())) {
      Catalog catalog = decode(reader);
      reader.digestConsumed(digest);
      return new CatalogSnapshot(
          catalog,
          new CatalogVersion(header.databaseIdString(), HexFormat.of().formatHex(digest.digest())));
    }
  }

  private static Catalog decode(PageRangeReader reader) {
    List<CatalogSet> sets = new ArrayList<>(Catalog.SET_ORDER.size());
    for (String setName : Catalog.SET_ORDER) {
      sets.add(readSet(reader, setName));
    }
    long consumedBytes = reader.position();
    Catalog catalog =
        new Catalog(
            sets.get(0),
            sets.get(1),
            sets.get(2),
            sets.get(3),
            sets.get(4),
            sets.get(5),
            sets.get(6),
            sets.get(7),
            sets.get(8),
            sets.get(9),
            consumedBytes);
    validate(catalog);
    return catalog;
  }

  private static CatalogSet readSet(PageRangeReader reader, String setName) {
    long setOffset = reader.position();
    long nextOid = reader.readU64();
    long count = reader.readVectorCount(MAX_ENTRIES_PER_SET, 1);
    List<CatalogEntry> entries = new ArrayList<>((int) Math.min(count, 4096));
    for (long i = 0; i < count; i++) {
      entries.add(readEntry(reader, setName, (int) i));
    }
    return new CatalogSet(setName, nextOid, entries);
  }

  private static CatalogEntry readEntry(
      PageRangeReader reader, String setName, int indexWithinSet) {
    long entryOffset = reader.position();
    int tag = reader.readU8();
    String name;
    long oid;
    boolean hasParent;
    try {
      name = reader.readString(MAX_STRING_BYTES);
      oid = reader.readU64();
      hasParent = reader.readBool();
    } catch (FormatException e) {
      throw entryFailure(reader, entryOffset, setName, indexWithinSet, tag, e);
    }
    CatalogEntry.Payload payload;
    try {
      payload =
          switch (tag) {
            case CatalogEntryTags.NODE_TABLE -> readTablePrefix(reader, name, tag);
            case CatalogEntryTags.REL_GROUP -> readTablePrefix(reader, name, tag);
            case CatalogEntryTags.SCALAR_MACRO -> readMacroPayload(reader, name);
            case CatalogEntryTags.SEQUENCE -> readSequencePayload(reader);
            case CatalogEntryTags.TYPE ->
                new CatalogEntry.TypePayload(readLogicalType(reader, name));
            case CatalogEntryTags.INDEX -> readIndexPayload(reader);
            case CatalogEntryTags.GRAPH -> new CatalogEntry.GraphPayload(reader.readBool());
            default ->
                throw new FormatException(
                    CatalogEntryTags.rejectionReason(tag)
                        + "; expected one of the serializable tags");
          };
    } catch (FormatException e) {
      throw entryFailure(reader, entryOffset, setName, indexWithinSet, tag, e);
    }
    return new CatalogEntry(
        tag,
        CatalogEntryTags.kindFor(tag),
        name,
        CatalogEntryId.ofUnsigned(oid),
        hasParent,
        entryOffset,
        payload);
  }

  private static FormatException entryFailure(
      PageRangeReader reader,
      long entryOffset,
      String setName,
      int index,
      int tag,
      Throwable cause) {
    return new FormatException(
        reader.sourceLocation(entryOffset)
            + ": entry "
            + index
            + " of set "
            + setName
            + " (tag "
            + tag
            + ") did not decode: "
            + cause.getMessage(),
        cause);
  }

  private static CatalogEntry.Payload readTablePrefix(
      PageRangeReader reader, String entryName, int tag) {
    String comment = reader.readString(MAX_STRING_BYTES);
    CatalogEntry.PropertyCollection properties =
        readPropertyCollection(reader, entryName, tag == CatalogEntryTags.NODE_TABLE);
    if (tag == CatalogEntryTags.NODE_TABLE) {
      return readNodeTablePayload(reader, entryName, properties);
    }
    return readRelGroupPayload(reader, properties);
  }

  private static CatalogEntry.PropertyCollection readPropertyCollection(
      PageRangeReader reader, String entryName, boolean nodeTable) {
    int nextColumnId = reader.readI32();
    int nextPropertyId = reader.readI32();
    if (nextColumnId < 0 || nextPropertyId < 0) {
      throw new FormatException(
          "entry "
              + entryName
              + " declares negative next column/property IDs "
              + nextColumnId
              + "/"
              + nextPropertyId);
    }
    long definitionCount = reader.readVectorCount(MAX_PROPERTIES, 1);
    long collectionOffset = reader.position();
    Map<Integer, CatalogEntry.PropertyDefinition> definitionsById =
        new LinkedHashMap<>((int) Math.min(definitionCount + 1, 64));
    for (long i = 0; i < definitionCount; i++) {
      long definitionOffset = reader.position();
      int propertyId = reader.readI32();
      String propertyName = reader.readString(MAX_STRING_BYTES);
      LogicalTypeFrame type = readLogicalType(reader, entryName);
      ParsedExpression defaultExpression = readExpression(reader, entryName);
      if (definitionsById.put(
              propertyId,
              new CatalogEntry.PropertyDefinition(
                  propertyId, propertyName, type, defaultExpression))
          != null) {
        throw new FormatException(
            reader.sourceLocation(definitionOffset)
                + ": entry "
                + entryName
                + " declares property ID "
                + propertyId
                + " twice");
      }
    }
    List<CatalogEntry.PropertyDefinition> definitions =
        definitionsById.entrySet().stream()
            .sorted(Map.Entry.comparingByKey())
            .map(Map.Entry::getValue)
            .toList();
    long columnMapOffset = reader.position();
    long columnMapCount = reader.readVectorCount(MAX_PROPERTIES, 8);
    Map<Integer, Integer> propertyToColumn =
        new LinkedHashMap<>((int) Math.min(columnMapCount + 1, 64));
    for (long i = 0; i < columnMapCount; i++) {
      int propertyId = reader.readI32();
      int columnId = reader.readI32();
      if (propertyToColumn.put(propertyId, columnId) != null) {
        throw new FormatException(
            reader.sourceLocation(columnMapOffset)
                + ": entry "
                + entryName
                + " maps property ID "
                + propertyId
                + " to a column twice");
      }
    }
    validatePropertyCollection(
        reader,
        entryName,
        nodeTable,
        nextColumnId,
        nextPropertyId,
        definitionsById,
        propertyToColumn,
        collectionOffset);
    return new CatalogEntry.PropertyCollection(
        nextColumnId, nextPropertyId, definitions, propertyToColumn);
  }

  private static void validatePropertyCollection(
      PageRangeReader reader,
      String entryName,
      boolean nodeTable,
      int nextColumnId,
      int nextPropertyId,
      Map<Integer, CatalogEntry.PropertyDefinition> definitionsById,
      Map<Integer, Integer> propertyToColumn,
      long collectionOffset) {
    // Property IDs stay inside [0, nextPropertyId). Dropped properties may leave property-ID
    // holes, but the checkpoint vacuum compacts column IDs, so the mapped column IDs are dense:
    // node tables over [0, definitionCount); rel-group tables over [1, definitionCount+1]
    // because column 0 is the implicit neighbor-ID column.
    for (Map.Entry<Integer, CatalogEntry.PropertyDefinition> entry : definitionsById.entrySet()) {
      int propertyId = entry.getKey();
      if (propertyId < 0 || propertyId >= nextPropertyId) {
        throw new FormatException(
            reader.sourceLocation(collectionOffset)
                + ": entry "
                + entryName
                + " declares property ID "
                + propertyId
                + " outside [0, "
                + nextPropertyId
                + ")");
      }
      Integer columnId = propertyToColumn.get(propertyId);
      if (columnId == null) {
        throw new FormatException(
            reader.sourceLocation(collectionOffset)
                + ": entry "
                + entryName
                + " property "
                + propertyId
                + " has no column mapping");
      }
      if (columnId < 0 || columnId >= nextColumnId) {
        throw new FormatException(
            reader.sourceLocation(collectionOffset)
                + ": entry "
                + entryName
                + " property "
                + propertyId
                + " maps to column "
                + columnId
                + " outside [0, "
                + nextColumnId
                + ")");
      }
    }
    if (propertyToColumn.size() != definitionsById.size()) {
      throw new FormatException(
          reader.sourceLocation(collectionOffset)
              + ": entry "
              + entryName
              + " maps "
              + propertyToColumn.size()
              + " properties but declares "
              + definitionsById.size());
    }
    Map<String, CatalogEntry.PropertyDefinition> byFoldedName = new HashMap<>();
    for (CatalogEntry.PropertyDefinition definition : definitionsById.values()) {
      CatalogEntry.PropertyDefinition duplicate =
          byFoldedName.put(CatalogNames.fold(definition.name()), definition);
      if (duplicate != null) {
        throw new FormatException(
            reader.sourceLocation(collectionOffset)
                + ": entry "
                + entryName
                + " declares duplicate case-insensitive property names "
                + duplicate.name()
                + " and "
                + definition.name());
      }
    }
    long expectedColumns = definitionsById.size();
    int firstColumn = nodeTable ? 0 : 1;
    boolean[] mappedColumns = new boolean[(int) expectedColumns];
    for (Integer columnId : propertyToColumn.values()) {
      if (columnId < firstColumn || columnId >= firstColumn + expectedColumns) {
        throw new FormatException(
            reader.sourceLocation(collectionOffset)
                + ": entry "
                + entryName
                + " maps a property to column "
                + columnId
                + " outside the dense range ["
                + firstColumn
                + ", "
                + (firstColumn + expectedColumns)
                + ")");
      }
      mappedColumns[columnId - firstColumn] = true;
    }
    boolean dense = true;
    for (boolean mapped : mappedColumns) {
      dense &= mapped;
    }
    if (!dense) {
      throw new FormatException(
          reader.sourceLocation(collectionOffset)
              + ": entry "
              + entryName
              + " column IDs are not dense over ["
              + firstColumn
              + ", "
              + (firstColumn + expectedColumns)
              + ")");
    }
  }

  private static CatalogEntry.NodeTablePayload readNodeTablePayload(
      PageRangeReader reader, String entryName, CatalogEntry.PropertyCollection properties) {
    String primaryKeyName = reader.readString(MAX_STRING_BYTES);
    long sortedByCount = reader.readVectorCount(MAX_PROPERTIES, 9);
    List<CatalogEntry.SortedByProperty> sortedBy = new ArrayList<>();
    for (long i = 0; i < sortedByCount; i++) {
      sortedBy.add(
          new CatalogEntry.SortedByProperty(
              reader.readString(MAX_STRING_BYTES), reader.readBool()));
    }
    boolean csr = reader.readBool();
    long csrChangeEpoch = reader.readU64();
    String storage = reader.readString(MAX_STRING_BYTES);
    int storageFormat = reader.readU8();
    CatalogEntry.Partitioning partitioning = null;
    boolean isPartitioned = reader.readBool();
    if (isPartitioned) {
      int methodCode = reader.readU8();
      String partitionColumnName = reader.readString(MAX_STRING_BYTES);
      int partitionColumnId = reader.readI32();
      long numPartitions = reader.readU64();
      long childCount = reader.readVectorCount(MAX_PROPERTIES, 8);
      List<Long> childTableIds = new ArrayList<>();
      for (long i = 0; i < childCount; i++) {
        childTableIds.add(reader.readU64());
      }
      long listKeyCount = reader.readVectorCount(MAX_PROPERTIES, 16);
      List<CatalogEntry.Partitioning.ListPartitionKey> listKeys = new ArrayList<>();
      for (long i = 0; i < listKeyCount; i++) {
        listKeys.add(
            new CatalogEntry.Partitioning.ListPartitionKey(
                reader.readString(MAX_STRING_BYTES), reader.readU64()));
      }
      partitioning =
          new CatalogEntry.Partitioning(
              methodCode,
              partitionColumnName,
              partitionColumnId,
              numPartitions,
              childTableIds,
              listKeys);
    }
    CatalogEntry.PartitionChild partitionChild = null;
    boolean isPartitionChild = reader.readBool();
    if (isPartitionChild) {
      partitionChild = new CatalogEntry.PartitionChild(reader.readU64(), reader.readU64());
    }
    requireKnownProperty(reader, entryName, properties, primaryKeyName, "primary key");
    for (CatalogEntry.SortedByProperty sorted : sortedBy) {
      requireKnownProperty(reader, entryName, properties, sorted.propertyName(), "sorted-by");
    }
    return new CatalogEntry.NodeTablePayload(
        properties,
        primaryKeyName,
        sortedBy,
        csr,
        csrChangeEpoch,
        storage,
        storageFormat,
        partitioning,
        partitionChild);
  }

  private static void requireKnownProperty(
      PageRangeReader reader,
      String entryName,
      CatalogEntry.PropertyCollection properties,
      String propertyName,
      String what) {
    for (CatalogEntry.PropertyDefinition definition : properties.definitions()) {
      if (CatalogNames.equal(definition.name(), propertyName)) {
        return;
      }
    }
    throw new FormatException(
        reader.sourceLocation(reader.position())
            + ": entry "
            + entryName
            + " names "
            + what
            + " property "
            + propertyName
            + " that the property collection does not declare");
  }

  private static CatalogEntry.RelGroupPayload readRelGroupPayload(
      PageRangeReader reader, CatalogEntry.PropertyCollection properties) {
    int srcMultiplicity = reader.readU8();
    int dstMultiplicity = reader.readU8();
    long directionOffset = reader.position();
    int storageDirection = reader.readU8();
    String storage = reader.readString(MAX_STRING_BYTES);
    boolean hasScanFunction = reader.readBool();
    long infoCount = reader.readVectorCount(MAX_REL_INFOS, 26);
    List<CatalogEntry.RelTableInfo> infos = new ArrayList<>();
    for (long i = 0; i < infoCount; i++) {
      long infoOffset = reader.position();
      long srcTableId = reader.readU64();
      long dstTableId = reader.readU64();
      long relTableOid = reader.readU64();
      int infoSrcMultiplicity = reader.readU8();
      int infoDstMultiplicity = reader.readU8();
      checkMultiplicity(reader, infoOffset + 24, infoSrcMultiplicity, "inner source");
      checkMultiplicity(reader, infoOffset + 25, infoDstMultiplicity, "inner destination");
      infos.add(
          new CatalogEntry.RelTableInfo(
              srcTableId, dstTableId, relTableOid, infoSrcMultiplicity, infoDstMultiplicity));
    }
    int storageFormat = reader.readU8();
    boolean csrSortedByDest = reader.readBool();
    long csrChangeEpoch = reader.readU64();
    checkMultiplicity(reader, directionOffset - 2, srcMultiplicity, "source");
    checkMultiplicity(reader, directionOffset - 1, dstMultiplicity, "destination");
    if (storageDirection > 2) {
      throw new FormatException(
          reader.sourceLocation(directionOffset)
              + ": unknown storage direction tag "
              + storageDirection);
    }
    if (infos.isEmpty()) {
      throw new FormatException(
          reader.sourceLocation(reader.position())
              + ": rel-group entry declares no inner relationship infos");
    }
    return new CatalogEntry.RelGroupPayload(
        properties,
        srcMultiplicity,
        dstMultiplicity,
        storageDirection,
        storage,
        hasScanFunction,
        infos,
        storageFormat,
        csrSortedByDest,
        csrChangeEpoch);
  }

  private static void checkMultiplicity(
      PageRangeReader reader, long offset, int code, String what) {
    if (code != 0 && code != 1) {
      throw new FormatException(
          reader.sourceLocation(offset) + ": unknown " + what + " multiplicity tag " + code);
    }
  }

  private static CatalogEntry.MacroPayload readMacroPayload(PageRangeReader reader, String name) {
    ParsedExpression expression = readExpression(reader, name);
    long positionalCount = reader.readVectorCount(MAX_ARGUMENTS, 9);
    List<String> positionalArguments = new ArrayList<>();
    for (long i = 0; i < positionalCount; i++) {
      positionalArguments.add(reader.readString(MAX_STRING_BYTES));
    }
    long defaultCount = reader.readVectorCount(MAX_ARGUMENTS, 9);
    List<CatalogEntry.MacroPayload.DefaultArgument> defaultArguments = new ArrayList<>();
    for (long i = 0; i < defaultCount; i++) {
      String argumentName = reader.readString(MAX_STRING_BYTES);
      defaultArguments.add(
          new CatalogEntry.MacroPayload.DefaultArgument(
              argumentName, readExpression(reader, name)));
    }
    return new CatalogEntry.MacroPayload(expression, positionalArguments, defaultArguments);
  }

  private static CatalogEntry.SequencePayload readSequencePayload(PageRangeReader reader) {
    long usageCount = reader.readU64();
    long currVal = reader.readI64();
    long increment = reader.readI64();
    long startValue = reader.readI64();
    long minValue = reader.readI64();
    long maxValue = reader.readI64();
    boolean cycle = reader.readBool();
    if (increment == 0) {
      throw new FormatException(
          reader.sourceLocation(reader.position()) + ": sequence frame declares increment 0");
    }
    return new CatalogEntry.SequencePayload(
        usageCount, currVal, increment, startValue, minValue, maxValue, cycle);
  }

  private static CatalogEntry.IndexPayload readIndexPayload(PageRangeReader reader) {
    String indexTypeName = reader.readString(MAX_STRING_BYTES);
    long tableId = reader.readU64();
    String indexName = reader.readString(MAX_STRING_BYTES);
    long propertyCount = reader.readVectorCount(MAX_PROPERTIES, 4);
    List<Integer> propertyIds = new ArrayList<>();
    for (long i = 0; i < propertyCount; i++) {
      propertyIds.add(reader.readI32());
    }
    long auxOffset = reader.position();
    long auxSize = reader.readU64();
    if (auxSize > MAX_INDEX_AUX_BYTES) {
      throw new FormatException(
          reader.sourceLocation(auxOffset)
              + ": index aux buffer of "
              + Long.toUnsignedString(auxSize)
              + " bytes exceeds the configured maximum of "
              + MAX_INDEX_AUX_BYTES);
    }
    byte[] auxBuffer = reader.readBytes((int) auxSize);
    return new CatalogEntry.IndexPayload(indexTypeName, tableId, indexName, propertyIds, auxBuffer);
  }

  /**
   * Decodes one version-47 {@code LogicalType} frame: identity prefix, then the extra-type-info
   * dispatch (UDT first, then list/array/struct physicals, then decimal). Nested, user-defined, and
   * extension frames reject through the stable placeholders with a bounded byte range.
   */
  public static LogicalTypeFrame readLogicalType(PageRangeReader reader, String entryName) {
    long frameOffset = reader.position();
    int logicalCode = reader.readU8();
    int physicalCode = reader.readU8();
    int categoryCode = reader.readU8();
    if (!SerializedLogicalType.isKnownLogicalCode(logicalCode)) {
      throw new FormatException(
          reader.sourceLocation(frameOffset) + ": unknown logical type code " + logicalCode);
    }
    if (!SerializedLogicalType.isKnownPhysicalCode(physicalCode)) {
      throw new FormatException(
          reader.sourceLocation(frameOffset) + ": unknown physical type code " + physicalCode);
    }
    LogicalTypeFrame.ExtraTypeInfo extra;
    if (categoryCode == TYPE_CATEGORY_UDT) {
      ExtensionTypes.reject(
          typeName(logicalCode, physicalCode),
          entryName,
          frameOffset,
          frameOffset + reader.remaining());
      throw new AssertionError("extension-type rejection returned");
    }
    if (categoryCode != TYPE_CATEGORY_INTERNAL) {
      throw new FormatException(
          reader.sourceLocation(frameOffset) + ": unknown type category " + categoryCode);
    }
    if (physicalCode == PHYSICAL_LIST
        || physicalCode == PHYSICAL_ARRAY
        || physicalCode == PHYSICAL_STRUCT) {
      NestedTypes.reject(
          typeName(logicalCode, physicalCode),
          entryName,
          frameOffset,
          frameOffset + reader.remaining());
      throw new AssertionError("nested-type rejection returned");
    }
    if (logicalCode == LOGICAL_DECIMAL) {
      int precision = reader.readI32();
      int scale = reader.readI32();
      // Native getPhysicalType rejects decimal precision above 38, so version 47 never persists
      // one.
      if (precision < 0 || precision > 38 || scale < 0 || scale > precision) {
        throw new FormatException(
            reader.sourceLocation(frameOffset)
                + ": decimal frame declares precision "
                + precision
                + " and scale "
                + scale);
      }
      extra = new LogicalTypeFrame.ExtraTypeInfo.DecimalOpaque(precision, scale);
    } else {
      extra = LogicalTypeFrame.ExtraTypeInfo.None.NONE;
    }
    validateTypePair(reader, frameOffset, entryName, logicalCode, physicalCode, extra);
    return new LogicalTypeFrame(
        new SerializedLogicalType(logicalCode, physicalCode, categoryCode), extra);
  }

  /**
   * The fixture-established logical-to-physical pairs of version 47 (native {@code
   * LogicalType::getPhysicalType}); a contradicting pair is invalid format, never reinterpreted.
   */
  private static void validateTypePair(
      PageRangeReader reader,
      long frameOffset,
      String entryName,
      int logicalCode,
      int physicalCode,
      LogicalTypeFrame.ExtraTypeInfo extra) {
    Integer expected = expectedPhysicalType(logicalCode, extra);
    if (expected == null) {
      return; // pair shape not pinned by the reader for this logical type
    }
    if (expected != physicalCode) {
      throw new FormatException(
          reader.sourceLocation(frameOffset)
              + ": entry "
              + entryName
              + " pairs logical type code "
              + logicalCode
              + " with physical type code "
              + physicalCode
              + "; version 47 writes physical type "
              + expected);
    }
  }

  private static String typeName(int logicalCode, int physicalCode) {
    return new SerializedLogicalType(logicalCode, physicalCode, 0).logicalName();
  }

  private static Integer expectedPhysicalType(
      int logicalCode, LogicalTypeFrame.ExtraTypeInfo extra) {
    return switch (logicalCode) {
      case 0 -> 0; // ANY
      case 22 -> 1; // BOOL
      case 23, 13 -> 2; // INT64, SERIAL
      case 35, 36, 37, 38, 39 -> 2; // TIMESTAMP and its SEC/MS/NS/TZ variants
      case 24, 34 -> 3; // INT32, DATE
      case 25 -> 4; // INT16
      case 26 -> 5; // INT8
      case 27 -> 6; // UINT64
      case 28 -> 7; // UINT32
      case 29 -> 8; // UINT16
      case 30 -> 9; // UINT8
      case 31, 59 -> 10; // INT128, UUID
      case 32 -> 11; // DOUBLE
      case 33 -> 12; // FLOAT
      case 40 -> 13; // INTERVAL
      case 42 -> 14; // INTERNAL_ID
      case 43 -> 17; // UINT128
      case 50, 51 -> 20; // STRING, BLOB
      case 60 -> 21; // JSON
      case 41 ->
          decimalPhysicalType((LogicalTypeFrame.ExtraTypeInfo.DecimalOpaque) extra); // DECIMAL
      case 52, 55 -> PHYSICAL_LIST; // LIST, MAP
      case 53 -> PHYSICAL_ARRAY; // ARRAY
      case 10, 11, 12, 54, 56 -> PHYSICAL_STRUCT; // NODE, REL, RECURSIVE_REL, STRUCT, UNION
      case 58 -> 25; // POINTER
      default -> null;
    };
  }

  private static int decimalPhysicalType(LogicalTypeFrame.ExtraTypeInfo.DecimalOpaque decimal) {
    if (decimal == null) {
      throw new FormatException("decimal logical type without its precision/scale extra frame");
    }
    if (decimal.precision() <= 4) {
      return 4; // INT16
    }
    if (decimal.precision() <= 9) {
      return 3; // INT32
    }
    if (decimal.precision() <= 18) {
      return 2; // INT64
    }
    return 10; // INT128
  }

  /**
   * Decodes one unevaluated parsed-expression frame: type byte, alias, raw name, recursive
   * children, then the per-type payload. The parameter and subquery variants are unreachable on
   * disk and fail deterministically; nothing is ever evaluated.
   */
  public static ParsedExpression readExpression(PageRangeReader reader, String entryName) {
    long frameOffset = reader.position();
    int type = reader.readU8();
    String alias = reader.readString(MAX_STRING_BYTES);
    String rawName = reader.readString(MAX_STRING_BYTES);
    long childCount = reader.readVectorCount(MAX_ARGUMENTS, MIN_EXPRESSION_BYTES);
    List<ParsedExpression> children = new ArrayList<>();
    for (long i = 0; i < childCount; i++) {
      children.add(readExpression(reader, entryName));
    }
    ParsedExpression.Payload payload =
        switch (type) {
          case EXPRESSION_LITERAL ->
              new ParsedExpression.Payload.Literal(readLiteral(reader, entryName));
          case EXPRESSION_VARIABLE ->
              new ParsedExpression.Payload.Variable(reader.readString(MAX_STRING_BYTES));
          case EXPRESSION_PROPERTY ->
              new ParsedExpression.Payload.Property(reader.readString(MAX_STRING_BYTES));
          case EXPRESSION_FUNCTION -> {
            boolean isDistinct = reader.readBool();
            String functionName = reader.readString(MAX_STRING_BYTES);
            long optionalCount = reader.readVectorCount(MAX_ARGUMENTS, 9);
            List<String> optionalArguments = new ArrayList<>();
            for (long i = 0; i < optionalCount; i++) {
              optionalArguments.add(reader.readString(MAX_STRING_BYTES));
            }
            yield new ParsedExpression.Payload.Function(
                isDistinct, functionName, optionalArguments);
          }
          case EXPRESSION_CASE_ELSE -> {
            boolean hasOperand = reader.readOptionalPresent();
            ParsedExpression operand = hasOperand ? readExpression(reader, entryName) : null;
            long alternativeCount =
                reader.readVectorCount(MAX_CASE_ALTERNATIVES, MIN_EXPRESSION_BYTES);
            List<ParsedExpression.Payload.Alternative> alternatives = new ArrayList<>();
            for (long i = 0; i < alternativeCount; i++) {
              alternatives.add(
                  new ParsedExpression.Payload.Alternative(
                      readExpression(reader, entryName), readExpression(reader, entryName)));
            }
            boolean hasElse = reader.readOptionalPresent();
            ParsedExpression elseExpression = hasElse ? readExpression(reader, entryName) : null;
            yield new ParsedExpression.Payload.Case(operand, alternatives, elseExpression);
          }
          case EXPRESSION_PARAMETER, EXPRESSION_SUBQUERY ->
              throw new FormatException(
                  reader.sourceLocation(frameOffset)
                      + ": expression type "
                      + type
                      + " is never serialized by version 47");
          default ->
              throw new FormatException(
                  reader.sourceLocation(frameOffset)
                      + ": expression type "
                      + type
                      + " is unreachable in the version-47 deserializer");
        };
    return new ParsedExpression(type, alias, rawName, children, payload);
  }

  /**
   * Decodes one native {@code Value} frame: logical type, null flag, child count, then the
   * physical-type payload. Fixed-width payloads become typed Java values. Nested list/array/struct
   * physicals cannot reach this frame - the logical-type decoder rejects them before any value byte
   * is read - so every remaining payload width is either decoded or fails with a width the
   * version-47 writer cannot emit.
   */
  public static ParsedExpression.LiteralValue readLiteral(
      PageRangeReader reader, String entryName) {
    LogicalTypeFrame type = readLogicalType(reader, entryName);
    boolean isNull = reader.readBool();
    int childrenSize = reader.readI32();
    if (childrenSize < 0) {
      throw new FormatException(
          reader.sourceLocation(reader.position()) + ": value frame declares negative child count");
    }
    // Native Value::serialize writes the payload unconditionally, including for null values; a
    // null string still serializes its empty body. Decoding always consumes the exact frame and
    // reports the payload as null when the native null flag is set.
    Object decoded =
        switch (type.physicalCode()) {
          case 1 -> (Object) reader.readBool(); // BOOL
          case 2 -> (Object) reader.readI64(); // INT64
          case 3 -> (Object) (long) reader.readI32(); // INT32
          case 4 -> (Object) (long) reader.readI16(); // INT16
          case 5 -> (Object) (long) (byte) reader.readU8(); // INT8
          case 6 -> (Object) reader.readU64(); // UINT64
          case 7 -> (Object) reader.readU32(); // UINT32
          case 8 -> (Object) (long) reader.readU16(); // UINT16
          case 9 -> (Object) (long) reader.readU8(); // UINT8
          case 11 -> (Object) Double.longBitsToDouble(reader.readI64()); // DOUBLE
          case 12 -> (Object) (double) Float.intBitsToFloat(reader.readI32()); // FLOAT
          case 20, 21 -> (Object) reader.readString(MAX_STRING_BYTES); // STRING, JSON
          case 0 -> {
            if (!isNull) {
              throw new FormatException(
                  reader.sourceLocation(reader.position())
                      + ": value frame with physical type ANY must be null");
            }
            yield null;
          }
          default -> readOpaqueValueBody(reader, type.physicalCode(), childrenSize);
        };
    Object value = isNull ? null : decoded;
    return new ParsedExpression.LiteralValue(type, isNull, childrenSize, value);
  }

  private static String readOpaqueValueBody(
      PageRangeReader reader, int physicalCode, int childrenSize) {
    // Exact encoded widths of the remaining valid physical payloads (value.cpp): int128 and
    // uint128 carry 16 bytes, interval 4+4+8, internal ID 8+8. POINTER is unreachable in native
    // Value::serialize, so version 47 never writes one.
    int width =
        switch (physicalCode) {
          case 10, 17 -> 16; // INT128, UINT128
          case 13 -> 16; // INTERVAL
          case 14 -> 16; // INTERNAL_ID
          default ->
              throw new FormatException(
                  reader.sourceLocation(reader.position())
                      + ": value frame uses physical type "
                      + physicalCode
                      + " whose payload width version 47 does not confirm");
        };
    reader.skip(width);
    return "opaque<" + physicalCode + "x" + childrenSize + ">";
  }

  /** The three native internal sets, whose OID space starts at the internal boundary. */
  private static boolean isInternalSetName(String name) {
    return name.equals("internalTables")
        || name.equals("internalSequences")
        || name.equals("internalFunctions");
  }

  /** Validation after structural decode: boundaries, watermarks, and duplicate names. */
  private static void validate(Catalog catalog) {
    Map<Long, CatalogEntry> nodeTablesById = new HashMap<>();
    List<CatalogEntry> relGroups = new ArrayList<>();
    for (CatalogSet set : catalog.sets()) {
      boolean internal = isInternalSetName(set.name());
      if (internal != set.isInternal()) {
        throw new FormatException(
            "set "
                + set.name()
                + " next OID "
                + Long.toUnsignedString(set.nextOid())
                + " sits on the wrong side of the internal boundary "
                + CatalogSet.INTERNAL_SET_START_OID);
      }
      if (internal && Long.compareUnsigned(set.nextOid(), CatalogSet.INTERNAL_SET_START_OID) < 0) {
        throw new FormatException(
            "internal set "
                + set.name()
                + " declares next OID "
                + Long.toUnsignedString(set.nextOid())
                + " below the internal boundary "
                + CatalogSet.INTERNAL_SET_START_OID);
      }
      Map<String, CatalogEntry> byName = new HashMap<>();
      for (CatalogEntry entry : set.entries()) {
        int boundary = Long.compareUnsigned(entry.oid().value(), CatalogSet.INTERNAL_SET_START_OID);
        if (internal != (boundary >= 0)) {
          throw new FormatException(
              "entry "
                  + entry.name()
                  + " (OID "
                  + entry.oidString()
                  + ") sits on the wrong side of the internal-set boundary for set "
                  + set.name());
        }
        if (boundary >= 0
            ? Long.compareUnsigned(entry.oid().value(), set.nextOid()) >= 0
            : entry.oid().value() >= set.nextOid()) {
          throw new FormatException(
              "entry "
                  + entry.name()
                  + " (OID "
                  + entry.oidString()
                  + ") is not below its set's next-OID watermark "
                  + Long.toUnsignedString(set.nextOid()));
        }
        CatalogEntry duplicate = byName.putIfAbsent(CatalogNames.fold(entry.name()), entry);
        if (duplicate != null) {
          throw new FormatException(
              "set "
                  + set.name()
                  + " declares duplicate case-insensitive entry names "
                  + duplicate.name()
                  + " and "
                  + entry.name());
        }
        if (entry.nativeTag() == CatalogEntryTags.NODE_TABLE) {
          nodeTablesById.put(entry.oid().value(), entry);
        } else if (entry.nativeTag() == CatalogEntryTags.REL_GROUP) {
          relGroups.add(entry);
        }
      }
    }
    for (CatalogEntry relGroup : relGroups) {
      CatalogEntry.RelGroupPayload payload = (CatalogEntry.RelGroupPayload) relGroup.payload();
      for (CatalogEntry.RelTableInfo info : payload.relTableInfos()) {
        requireDeclaredNodeTable(nodeTablesById, relGroup, info, true);
        requireDeclaredNodeTable(nodeTablesById, relGroup, info, false);
      }
    }
  }

  /**
   * Resolves one endpoint of a relationship-group inner info to a node-table entry of the same
   * snapshot (native {@code RelGroupCatalogEntry} never persists a dangling endpoint). OIDs keep
   * their two's-complement form, so public and internal node tables share one lookup space.
   */
  private static void requireDeclaredNodeTable(
      Map<Long, CatalogEntry> nodeTablesById,
      CatalogEntry relGroup,
      CatalogEntry.RelTableInfo info,
      boolean source) {
    long tableId = source ? info.srcTableId() : info.dstTableId();
    CatalogEntry nodeTable = nodeTablesById.get(tableId);
    if (nodeTable == null) {
      throw new FormatException(
          "rel-group entry "
              + relGroup.name()
              + " (OID "
              + relGroup.oidString()
              + ") declares an inner relationship table (OID "
              + Long.toUnsignedString(info.relTableOid())
              + ") whose "
              + (source ? "source" : "destination")
              + " node table ID "
              + Long.toUnsignedString(tableId)
              + " the catalog does not declare");
    }
  }
}
