package io.github.semyonsinchenko.ladybug4j.catalog.testing;

import io.github.semyonsinchenko.ladybug4j.catalog.Catalog;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntryId;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntryKind;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntryTags;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogNames;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSet;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogVersion;
import io.github.semyonsinchenko.ladybug4j.catalog.LogicalTypeFrame;
import io.github.semyonsinchenko.ladybug4j.catalog.ParsedExpression;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.SerializedLogicalType;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A catalog built in code for tests: node tables and relationship tables declared in DDL order,
 * built into the {@link CatalogSnapshot} native Ladybug {@code v0.22.1} writes for the same DDL.
 *
 * <pre>{@code
 * CatalogSnapshot snapshot =
 *     new TestCatalog()
 *         .node("Person", "id", property("id", INT64), property("name", STRING))
 *         .rel("Knows", "Person", "Person", property("since", INT64))
 *         .build();
 * }</pre>
 *
 * <p>Identifiers follow native DDL: every table takes the next table OID in declaration order, and
 * a relationship table first assigns its inner table OID, then its group OID. Node property {@code
 * i} has property and column ID {@code i}. A relationship table's implicit {@code _ID} property is
 * property 0 at column 1 (column 0 is the neighbor ID), and its declared property {@code i} is
 * property {@code i + 1} at column {@code i + 2}. Every default is the plain {@code LITERAL NULL}
 * of a {@code CREATE}. These facts are checked against native catalogs by the storage in-memory
 * conformance test.
 *
 * <p>Declarations fail with {@link IllegalArgumentException} on input native DDL refuses or the
 * native node scan cannot decode: a property type outside the scan types, a duplicate table or
 * property, a primary key that is not a property, and an endpoint that is not a declared node
 * table.
 */
public final class TestCatalog {

  /** The native expression type byte of a literal ({@code ExpressionType::LITERAL}). */
  private static final int LITERAL_EXPRESSION = 70;

  /** The native expression type byte of a function call ({@code ExpressionType::FUNCTION}). */
  private static final int FUNCTION_EXPRESSION = 110;

  /**
   * The property types without extra type information that the native node and relationship column
   * scans decode; {@link #DECLARED_TYPES} adds the types that need their complete type.
   */
  private static final Set<LogicalTypeId> SCAN_TYPES =
      Set.of(
          LogicalTypeId.INT64,
          LogicalTypeId.INT32,
          LogicalTypeId.INT16,
          LogicalTypeId.INT8,
          LogicalTypeId.UINT64,
          LogicalTypeId.UINT32,
          LogicalTypeId.UINT16,
          LogicalTypeId.UINT8,
          LogicalTypeId.INT128,
          LogicalTypeId.UINT128,
          LogicalTypeId.DOUBLE,
          LogicalTypeId.FLOAT,
          LogicalTypeId.DATE,
          LogicalTypeId.TIMESTAMP,
          LogicalTypeId.TIMESTAMP_SEC,
          LogicalTypeId.TIMESTAMP_MS,
          LogicalTypeId.TIMESTAMP_NS,
          LogicalTypeId.TIMESTAMP_TZ,
          LogicalTypeId.BOOL,
          LogicalTypeId.STRING,
          LogicalTypeId.SERIAL,
          LogicalTypeId.INTERVAL);

  /** The parameterized property types the native read path decodes, given their complete type. */
  private static final Set<LogicalTypeId> PARAMETERIZED_TYPES =
      Set.of(
          LogicalTypeId.DECIMAL,
          LogicalTypeId.LIST,
          LogicalTypeId.ARRAY,
          LogicalTypeId.STRUCT,
          LogicalTypeId.MAP,
          LogicalTypeId.UNION);

  /** One declared property: a name and its complete logical type. */
  public record Property(String name, LogicalType type) {}

  /** The directions a relationship table stores (native {@code ExtendDirection} storage codes). */
  public enum StoredDirections {
    FWD(0),
    BWD(1),
    BOTH(2);

    private final int code;

    StoredDirections(int code) {
      this.code = code;
    }

    /** The catalog's storage-direction code. */
    public int code() {
      return code;
    }
  }

  /** A relationship endpoint multiplicity (native {@code RelMultiplicity} codes). */
  public enum Multiplicity {
    MANY(0),
    ONE(1);

    private final int code;

    Multiplicity(int code) {
      this.code = code;
    }

    /** The catalog's multiplicity code. */
    public int code() {
      return code;
    }
  }

  private final List<CatalogEntry> entries = new ArrayList<>();
  private final Map<String, Long> nodeIds = new HashMap<>();
  private final Set<String> tableNames = new HashSet<>();
  private long nextOid;
  private List<String> entryOrder = List.of();

  /**
   * A property declaration of a type without extra type information; a parameterized type such as
   * {@code DECIMAL} or {@code LIST} needs {@link #property(String, LogicalType)}.
   */
  public static Property property(String name, LogicalTypeId type) {
    return new Property(name, LogicalType.of(type));
  }

  /**
   * A property declaration of a complete type, which may be parameterized, such as {@code
   * DECIMAL(18, 3)} or {@code STRUCT(a INT64, b STRING[])}. A catalog-only test may declare {@code
   * SERIAL}; in-memory tables still refuse columns they cannot hold.
   */
  public static Property property(String name, LogicalType type) {
    return new Property(name, type);
  }

  /** Declares a node table; its primary key names one of its properties. */
  public TestCatalog node(String name, String primaryKey, Property... properties) {
    requireNewTable(name);
    List<Property> declared = List.of(properties);
    requireProperties(name, declared);
    boolean found = false;
    for (Property property : declared) {
      found |= CatalogNames.fold(property.name()).equals(CatalogNames.fold(primaryKey));
    }
    if (!found) {
      throw new IllegalArgumentException(
          "table " + name + ": primary key " + primaryKey + " is not a property of the table");
    }
    List<CatalogEntry.PropertyDefinition> definitions = new ArrayList<>();
    Map<Integer, Integer> columns = new LinkedHashMap<>();
    for (int i = 0; i < declared.size(); i++) {
      definitions.add(nodeDefinition(i, name, declared.get(i)));
      columns.put(i, i);
    }
    CatalogEntry.PropertyCollection collection =
        new CatalogEntry.PropertyCollection(declared.size(), declared.size(), definitions, columns);
    long oid = nextOid++;
    entries.add(
        new CatalogEntry(
            CatalogEntryTags.NODE_TABLE,
            CatalogEntryKind.TABLE,
            name,
            new CatalogEntryId(oid),
            false,
            0,
            new CatalogEntry.NodeTablePayload(
                "", collection, primaryKey, List.of(), false, 0, "", 0, null, null)));
    nodeIds.put(CatalogNames.fold(name), oid);
    tableNames.add(CatalogNames.fold(name));
    return this;
  }

  /** Declares a relationship table stored in both directions, {@code MANY} to {@code MANY}. */
  public TestCatalog rel(String name, String src, String dst, Property... properties) {
    return rel(
        name, src, dst, StoredDirections.BOTH, Multiplicity.MANY, Multiplicity.MANY, properties);
  }

  /** Declares a relationship table with explicit stored directions and multiplicities. */
  public TestCatalog rel(
      String name,
      String src,
      String dst,
      StoredDirections directions,
      Multiplicity srcMultiplicity,
      Multiplicity dstMultiplicity,
      Property... properties) {
    requireNewTable(name);
    long srcId = endpoint(name, "source", src);
    long dstId = endpoint(name, "destination", dst);
    List<Property> declared = List.of(properties);
    requireProperties(name, declared);
    for (Property property : declared) {
      if (CatalogNames.fold(property.name()).equals(CatalogNames.fold("_ID"))) {
        throw new IllegalArgumentException(
            "table " + name + ": property _ID is the implicit relationship ID");
      }
      if (property.type().id() == LogicalTypeId.SERIAL) {
        throw new IllegalArgumentException(
            "table " + name + ": property " + property.name() + " is SERIAL, a node-only type");
      }
    }
    List<CatalogEntry.PropertyDefinition> definitions = new ArrayList<>();
    Map<Integer, Integer> columns = new LinkedHashMap<>();
    definitions.add(
        new CatalogEntry.PropertyDefinition(
            0, "_ID", frame(LogicalType.INTERNAL_ID), nullDefault(LogicalType.ANY)));
    columns.put(0, 1);
    for (int i = 0; i < declared.size(); i++) {
      definitions.add(definition(i + 1, declared.get(i).name(), declared.get(i).type()));
      columns.put(i + 1, i + 2);
    }
    CatalogEntry.PropertyCollection collection =
        new CatalogEntry.PropertyCollection(
            declared.size() + 2, declared.size() + 1, definitions, columns);
    long innerOid = nextOid++;
    long groupOid = nextOid++;
    entries.add(
        new CatalogEntry(
            CatalogEntryTags.REL_GROUP,
            CatalogEntryKind.TABLE,
            name,
            new CatalogEntryId(groupOid),
            false,
            0,
            new CatalogEntry.RelGroupPayload(
                "",
                collection,
                srcMultiplicity.code(),
                dstMultiplicity.code(),
                directions.code(),
                "",
                false,
                List.of(
                    new CatalogEntry.RelTableInfo(
                        srcId, dstId, innerOid, srcMultiplicity.code(), dstMultiplicity.code())),
                0,
                false,
                0)));
    tableNames.add(CatalogNames.fold(name));
    return this;
  }

  /**
   * Stores the table entries in {@code names} order instead of declaration order. Native writes its
   * table set in hash-map iteration order, and the planner breaks some ties by entry order, so a
   * shared schema states the order of its native catalog. Identifiers keep declaration order.
   */
  public TestCatalog entryOrder(String... names) {
    entryOrder = List.of(names);
    return this;
  }

  /** The snapshot of every table declared so far; later declarations do not change it. */
  public CatalogSnapshot build() {
    List<CatalogEntry> stored = ordered();
    Catalog catalog =
        new Catalog(
            new CatalogSet("tables", nextOid, stored),
            empty("sequences", 0),
            empty("functions", 0),
            empty("types", 0),
            empty("indexes", 0),
            empty("macros", 0),
            empty("internalTables", CatalogSet.INTERNAL_SET_START_OID),
            empty("internalSequences", CatalogSet.INTERNAL_SET_START_OID),
            empty("internalFunctions", CatalogSet.INTERNAL_SET_START_OID),
            empty("graphs", 0),
            0);
    return new CatalogSnapshot(catalog, new CatalogVersion("test-catalog", sha256(stored)));
  }

  private List<CatalogEntry> ordered() {
    if (entryOrder.isEmpty()) {
      return List.copyOf(entries);
    }
    Map<String, CatalogEntry> byName = new HashMap<>();
    for (CatalogEntry entry : entries) {
      byName.put(CatalogNames.fold(entry.name()), entry);
    }
    List<CatalogEntry> stored = new ArrayList<>();
    for (String name : entryOrder) {
      CatalogEntry entry = byName.remove(CatalogNames.fold(name));
      if (entry == null) {
        throw new IllegalArgumentException("entry order names " + name + " twice or undeclared");
      }
      stored.add(entry);
    }
    if (!byName.isEmpty()) {
      throw new IllegalArgumentException(
          "entry order omits " + new java.util.TreeSet<>(byName.keySet()));
    }
    return stored;
  }

  private void requireNewTable(String name) {
    if (tableNames.contains(CatalogNames.fold(name))) {
      throw new IllegalArgumentException("table " + name + " is declared twice");
    }
  }

  private static void requireProperties(String table, List<Property> properties) {
    Set<String> names = new HashSet<>();
    for (Property property : properties) {
      if (!names.add(CatalogNames.fold(property.name()))) {
        throw new IllegalArgumentException(
            "table " + table + ": property " + property.name() + " is declared twice");
      }
      if (!decodable(property.type(), true)) {
        throw new IllegalArgumentException(
            "table "
                + table
                + ": property "
                + property.name()
                + " has type "
                + property.type()
                + ", which the native node scan does not decode");
      }
    }
  }

  /** Whether the native read path decodes a property of {@code type}; SERIAL only at the top. */
  private static boolean decodable(LogicalType type, boolean topLevel) {
    LogicalTypeId id = type.id();
    if (id == LogicalTypeId.SERIAL) {
      return topLevel;
    }
    if (SCAN_TYPES.contains(id)) {
      return true;
    }
    if (!PARAMETERIZED_TYPES.contains(id)) {
      return false;
    }
    return switch (type.extraTypeInfo()) {
      case LogicalType.DecimalTypeInfo decimal -> true;
      case LogicalType.ListTypeInfo list -> decodable(list.child(), false);
      case LogicalType.ArrayTypeInfo array -> decodable(array.child(), false);
      case LogicalType.StructTypeInfo struct -> {
        for (LogicalType.StructField field : struct.fields()) {
          if (!decodable(field.type(), false)) {
            yield false;
          }
        }
        yield true;
      }
      case LogicalType.None none -> false;
    };
  }

  private long endpoint(String rel, String role, String node) {
    Long id = nodeIds.get(CatalogNames.fold(node));
    if (id == null) {
      throw new IllegalArgumentException(
          "table " + rel + ": " + role + " " + node + " is not a declared node table");
    }
    return id;
  }

  private static CatalogEntry.PropertyDefinition definition(
      int propertyId, String name, LogicalType type) {
    return new CatalogEntry.PropertyDefinition(propertyId, name, frame(type), nullDefault(type));
  }

  /**
   * A node property; a SERIAL property defaults to {@code NEXTVAL('<table>_<property>_serial')} as
   * natively. The sequence entry native also writes is not modelled: no reader binds against it.
   */
  private static CatalogEntry.PropertyDefinition nodeDefinition(
      int propertyId, String table, Property property) {
    if (property.type().id() != LogicalTypeId.SERIAL) {
      return definition(propertyId, property.name(), property.type());
    }
    ParsedExpression sequence =
        new ParsedExpression(
            LITERAL_EXPRESSION,
            "",
            "",
            List.of(),
            new ParsedExpression.Payload.Literal(
                new ParsedExpression.LiteralValue(
                    frame(LogicalType.STRING),
                    false,
                    0,
                    table + "_" + property.name() + "_serial")));
    ParsedExpression nextValue =
        new ParsedExpression(
            FUNCTION_EXPRESSION,
            "",
            "",
            List.of(sequence),
            new ParsedExpression.Payload.Function(false, "NEXTVAL", List.of()));
    return new CatalogEntry.PropertyDefinition(
        propertyId, property.name(), frame(property.type()), nextValue);
  }

  private static LogicalTypeFrame frame(LogicalType type) {
    return new LogicalTypeFrame(
        new SerializedLogicalType(
            type.id().nativeCode(),
            type.physicalType().nativeCode(),
            SerializedLogicalType.CATEGORY_INTERNAL),
        type);
  }

  /** The {@code LITERAL NULL} default frame a plain {@code CREATE} writes. */
  private static ParsedExpression nullDefault(LogicalType type) {
    return new ParsedExpression(
        LITERAL_EXPRESSION,
        "",
        "NULL",
        List.of(),
        new ParsedExpression.Payload.Literal(
            new ParsedExpression.LiteralValue(frame(type), true, 0, null)));
  }

  private static CatalogSet empty(String name, long nextOid) {
    return new CatalogSet(name, nextOid, List.of());
  }

  private static String sha256(List<CatalogEntry> entries) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      for (CatalogEntry entry : entries) {
        digest.update(entry.toString().getBytes(StandardCharsets.UTF_8));
      }
      return HexFormat.of().formatHex(digest.digest());
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
