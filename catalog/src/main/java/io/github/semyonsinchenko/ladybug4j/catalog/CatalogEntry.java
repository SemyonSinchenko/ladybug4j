package io.github.semyonsinchenko.ladybug4j.catalog;

import io.github.semyonsinchenko.ladybug4j.catalog.internal.CatalogEntryTags;
import io.github.semyonsinchenko.ladybug4j.catalog.internal.CatalogNames;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * One decoded catalog entry: the native base record (wire tag, name, OID, parent flag) plus the
 * kind payload, mirroring native {@code CatalogEntry} and its per-kind subclasses without the C++
 * inheritance. The {@link CatalogEntryKind} is the Java-side stable identity; {@link #nativeTag()}
 * is the fixture-established wire byte recorded by {@link CatalogEntryTags}; {@link
 * #sourceOffset()} is the entry's start offset inside its decoded catalog section, for reports and
 * diagnostics.
 *
 * <p>Entries are immutable snapshot members. Frame-level kinds whose semantics are outside the
 * benchmark path (sequence, type, macro, graph, index) decode exactly and publish with the support
 * status of their contract; they never claim implemented semantics.
 *
 * <p>Lifetime: immutable metadata decoded into pure Java heap ({@code IMMUTABLE_PLAN}).
 */
public record CatalogEntry(
    int nativeTag,
    CatalogEntryKind kind,
    String name,
    CatalogEntryId oid,
    boolean hasParent,
    long sourceOffset,
    Payload payload) {

  /** The per-kind payload of one entry. */
  public sealed interface Payload {
    /** The kind-specific support note rendered by reports. */
    String supportNote();

    /**
     * The property collection of a table entry; only the table payloads carry one, so non-table
     * kinds throw {@link UnsupportedOperationException}.
     */
    PropertyCollection properties();
  }

  /**
   * One property definition of a table entry: the column name, the logical type frame, and the
   * embedded unevaluated default-expression frame (a plain {@code CREATE} writes {@code LITERAL
   * NULL}).
   */
  public record PropertyDefinition(
      int propertyId, String name, LogicalTypeFrame type, ParsedExpression defaultExpression) {

    /** Compact rendering {@code name TYPE}, as the native {@code toCypher} property list shows. */
    @Override
    public String toString() {
      return name + " " + type;
    }
  }

  /**
   * The property collection of a table entry. {@code definitions} is ordered by property ID (native
   * serializes a sorted map); {@link #propertyIdToColumnId()} preserves the native hash order of
   * the unordered column map, which decoding must not assume to be sorted.
   */
  public record PropertyCollection(
      int nextColumnId,
      int nextPropertyId,
      List<PropertyDefinition> definitions,
      Map<Integer, Integer> propertyIdToColumnId) {

    public PropertyCollection {
      definitions = List.copyOf(definitions);
      propertyIdToColumnId = Map.copyOf(propertyIdToColumnId);
    }

    /** The column ID a property decodes to, or -1 when the map omits it (structurally invalid). */
    public int columnIdOf(int propertyId) {
      Integer columnId = propertyIdToColumnId.get(propertyId);
      return columnId == null ? -1 : columnId;
    }

    /** The ordered case-insensitive {@code name -> type} view used by reports and comparisons. */
    public Map<String, LogicalTypeFrame> definitionsByName() {
      Map<String, LogicalTypeFrame> byName = new TreeMap<>();
      for (PropertyDefinition definition : definitions) {
        byName.put(CatalogNames.fold(definition.name()), definition.type());
      }
      return byName;
    }
  }

  /** One node-table {@code SORTED BY} property with its direction flag. */
  public record SortedByProperty(String propertyName, boolean ascending) {}

  /**
   * Native partitioning metadata of a node-table entry (version-46 frame, list keys from version
   * 47). Partitioned variants are consumed exactly and reported as explicit placeholders; no
   * partition semantics are implemented.
   */
  public record Partitioning(
      int methodCode,
      String columnName,
      int columnId,
      long numPartitions,
      List<Long> childTableIds,
      List<ListPartitionKey> listPartitionKeys) {

    public Partitioning {
      childTableIds = List.copyOf(childTableIds);
      listPartitionKeys = List.copyOf(listPartitionKeys);
    }

    /** One encoded list-partition key and the child table owning it. */
    public record ListPartitionKey(EncodedKey encodedKey, long childTableId) {}

    /** Stable method rendering ({@code HASH}, {@code RANGE}, {@code LIST}, or the raw code). */
    public String methodName() {
      return switch (methodCode) {
        case 0 -> "HASH";
        case 1 -> "RANGE";
        case 2 -> "LIST";
        default -> "PARTITION<" + methodCode + ">";
      };
    }
  }

  /**
   * An encoded LIST partition key: the native key bytes, which need not be UTF-8 (an {@code INT64}
   * key is its little-endian bytes). Equality compares content.
   */
  public record EncodedKey(byte[] bytes) {

    /** The key of the initial unkeyed LIST child and of HASH children. */
    public static final EncodedKey EMPTY = new EncodedKey(new byte[0]);

    public EncodedKey {
      bytes = bytes.clone();
    }

    @Override
    public byte[] bytes() {
      return bytes.clone();
    }

    /** Whether the key has no bytes. */
    public boolean isEmpty() {
      return bytes.length == 0;
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof EncodedKey that && java.util.Arrays.equals(bytes, that.bytes);
    }

    @Override
    public int hashCode() {
      return java.util.Arrays.hashCode(bytes);
    }

    /** Lowercase hex of the key bytes. */
    @Override
    public String toString() {
      return java.util.HexFormat.of().formatHex(bytes);
    }
  }

  /**
   * The partition-child back reference of a partitioned parent's child table, with the child's copy
   * of its parent's encoded LIST key: empty for HASH children and the initial unkeyed LIST child.
   */
  public record PartitionChild(
      long parentTableId, long partitionIndex, EncodedKey listPartitionKey) {

    public PartitionChild {
      java.util.Objects.requireNonNull(listPartitionKey, "listPartitionKey");
    }
  }

  /**
   * Stable rendering of a native {@code StorageFormat} code: {@code NONE}, {@code ICEBUG_DISK},
   * {@code LANCE}, or {@code FORMAT<n>} for a raw code.
   */
  public static String storageFormatName(int code) {
    return switch (code) {
      case 0 -> "NONE";
      case 1 -> "ICEBUG_DISK";
      case 2 -> "LANCE";
      default -> "FORMAT<" + code + ">";
    };
  }

  /** Node-table payload; {@code comment} is native's {@code COMMENT ON TABLE} text, or empty. */
  public record NodeTablePayload(
      String comment,
      PropertyCollection properties,
      String primaryKeyName,
      List<SortedByProperty> sortedByProperties,
      boolean csr,
      long csrChangeEpoch,
      String storage,
      int storageFormatCode,
      Partitioning partitioning,
      PartitionChild partitionChild)
      implements Payload {
    public NodeTablePayload {
      sortedByProperties = List.copyOf(sortedByProperties);
    }

    @Override
    public PropertyCollection properties() {
      return properties;
    }

    @Override
    public String supportNote() {
      if (partitioning != null) {
        return "partitioned node table metadata decoded; partitioning is an explicit placeholder";
      }
      return "metadata decoded; column payloads are later-stage scope";
    }
  }

  /** One inner relationship-table info of a rel-group entry. */
  public record RelTableInfo(
      long srcTableId,
      long dstTableId,
      long relTableOid,
      int srcMultiplicityCode,
      int dstMultiplicityCode) {

    /** Stable multiplicity rendering ({@code MANY}, {@code ONE}, or the raw code). */
    public static String multiplicityName(int code) {
      return switch (code) {
        case 0 -> "MANY";
        case 1 -> "ONE";
        default -> "MULTIPLICITY<" + code + ">";
      };
    }
  }

  /** Relationship-group payload; {@code comment} is as for {@link NodeTablePayload}. */
  public record RelGroupPayload(
      String comment,
      PropertyCollection properties,
      int srcMultiplicityCode,
      int dstMultiplicityCode,
      int storageDirectionCode,
      String storage,
      boolean hasScanFunction,
      List<RelTableInfo> relTableInfos,
      int storageFormatCode,
      boolean csrSortedByDest,
      long csrChangeEpoch)
      implements Payload {
    public RelGroupPayload {
      relTableInfos = List.copyOf(relTableInfos);
    }

    @Override
    public PropertyCollection properties() {
      return properties;
    }

    /** Stable direction rendering ({@code FWD}, {@code BWD}, {@code BOTH}, or the raw code). */
    public String storageDirectionName() {
      return switch (storageDirectionCode) {
        case 0 -> "FWD";
        case 1 -> "BWD";
        case 2 -> "BOTH";
        default -> "DIRECTION<" + storageDirectionCode + ">";
      };
    }

    @Override
    public String supportNote() {
      return "rel-group metadata decoded; CSR scans are later-stage scope";
    }
  }

  /** Index payload: the declared index facts plus the explicitly sized opaque aux buffer. */
  public record IndexPayload(
      String indexTypeName,
      long tableId,
      String indexName,
      List<Integer> propertyIds,
      byte[] auxBuffer)
      implements Payload {
    public IndexPayload {
      propertyIds = List.copyOf(propertyIds);
      auxBuffer = auxBuffer == null ? new byte[0] : auxBuffer.clone();
    }

    /** The opaque auxiliary buffer size in bytes; contents are never interpreted. */
    public int auxBufferSize() {
      return auxBuffer.length;
    }

    /** Content equality: array identity would break the repeated-decode snapshot contract. */
    @Override
    public boolean equals(Object other) {
      return other instanceof IndexPayload that
          && indexTypeName.equals(that.indexTypeName)
          && tableId == that.tableId
          && indexName.equals(that.indexName)
          && propertyIds.equals(that.propertyIds)
          && java.util.Arrays.equals(auxBuffer, that.auxBuffer);
    }

    @Override
    public int hashCode() {
      int result = indexTypeName.hashCode();
      result = 31 * result + Long.hashCode(tableId);
      result = 31 * result + indexName.hashCode();
      result = 31 * result + propertyIds.hashCode();
      result = 31 * result + java.util.Arrays.hashCode(auxBuffer);
      return result;
    }

    @Override
    public String supportNote() {
      return "index declaration decoded; index content is later-stage scope";
    }

    @Override
    public PropertyCollection properties() {
      throw new UnsupportedOperationException("index entries carry no property collection");
    }
  }

  /** Sequence payload, decoded at frame level with placeholder semantics. */
  public record SequencePayload(
      long usageCount,
      long currVal,
      long increment,
      long startValue,
      long minValue,
      long maxValue,
      boolean cycle)
      implements Payload {
    @Override
    public String supportNote() {
      return "sequence frame decoded; sequence semantics are placeholders";
    }

    @Override
    public PropertyCollection properties() {
      throw new UnsupportedOperationException("sequence entries carry no property collection");
    }
  }

  /** Type payload: one user-registered type entry with its logical type frame. */
  public record TypePayload(LogicalTypeFrame type) implements Payload {
    @Override
    public String supportNote() {
      return "type entry decoded; user-defined type semantics are placeholders";
    }

    @Override
    public PropertyCollection properties() {
      throw new UnsupportedOperationException("type entries carry no property collection");
    }
  }

  /** Macro payload: the unevaluated macro expression, positional args, and default args. */
  public record MacroPayload(
      ParsedExpression expression,
      List<String> positionalArguments,
      List<DefaultArgument> defaultArguments)
      implements Payload {
    public MacroPayload {
      positionalArguments = List.copyOf(positionalArguments);
      defaultArguments = List.copyOf(defaultArguments);
    }

    /** One named default argument of a macro. */
    public record DefaultArgument(String name, ParsedExpression expression) {}

    @Override
    public String supportNote() {
      return "macro frame decoded; macro expansion is placeholder scope";
    }

    @Override
    public PropertyCollection properties() {
      throw new UnsupportedOperationException("macro entries carry no property collection");
    }
  }

  /** Graph payload. */
  public record GraphPayload(boolean isAnyGraph) implements Payload {
    @Override
    public String supportNote() {
      return "graph entry decoded; graph queries are later-stage scope";
    }

    @Override
    public PropertyCollection properties() {
      throw new UnsupportedOperationException("graph entries carry no property collection");
    }
  }

  /** Whether this entry is a table entry ({@code NODE_TABLE} or {@code REL_GROUP} wire tag). */
  public boolean isTableEntry() {
    return nativeTag == CatalogEntryTags.NODE_TABLE || nativeTag == CatalogEntryTags.REL_GROUP;
  }

  /** The entry OID rendered in the native unsigned form. */
  public String oidString() {
    return oid.toUnsignedString();
  }
}
