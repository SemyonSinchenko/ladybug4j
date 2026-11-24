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

  /** The property types the native node and relationship column scans decode. */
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
          LogicalTypeId.STRING);

  /** One declared property: a name and a logical type. */
  public record Property(String name, LogicalTypeId type) {}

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

  /** A property declaration. */
  public static Property property(String name, LogicalTypeId type) {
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
      definitions.add(definition(i, declared.get(i).name(), declared.get(i).type()));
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
                collection, primaryKey, List.of(), false, 0, "", 0, null, null)));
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
    }
    List<CatalogEntry.PropertyDefinition> definitions = new ArrayList<>();
    Map<Integer, Integer> columns = new LinkedHashMap<>();
    definitions.add(
        new CatalogEntry.PropertyDefinition(
            0, "_ID", frame(LogicalTypeId.INTERNAL_ID), nullDefault(LogicalTypeId.ANY)));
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

  /** The snapshot of every table declared so far; later declarations do not change it. */
  public CatalogSnapshot build() {
    Catalog catalog =
        new Catalog(
            new CatalogSet("tables", nextOid, entries),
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
    return new CatalogSnapshot(catalog, new CatalogVersion("test-catalog", sha256(entries)));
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
      if (!SCAN_TYPES.contains(property.type())) {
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

  private long endpoint(String rel, String role, String node) {
    Long id = nodeIds.get(CatalogNames.fold(node));
    if (id == null) {
      throw new IllegalArgumentException(
          "table " + rel + ": " + role + " " + node + " is not a declared node table");
    }
    return id;
  }

  private static CatalogEntry.PropertyDefinition definition(
      int propertyId, String name, LogicalTypeId type) {
    return new CatalogEntry.PropertyDefinition(propertyId, name, frame(type), nullDefault(type));
  }

  private static LogicalTypeFrame frame(LogicalTypeId type) {
    return LogicalTypeFrame.scalar(
        new SerializedLogicalType(
            type.nativeCode(),
            type.physicalType().nativeCode(),
            SerializedLogicalType.CATEGORY_INTERNAL));
  }

  /** The {@code LITERAL NULL} default frame a plain {@code CREATE} writes. */
  private static ParsedExpression nullDefault(LogicalTypeId type) {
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
