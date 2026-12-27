package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.catalog.Catalog;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSet;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogVersion;
import io.github.semyonsinchenko.ladybug4j.catalog.LogicalTypeFrame;
import io.github.semyonsinchenko.ladybug4j.catalog.internal.CatalogNames;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.SerializedLogicalType;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.IndexConstraintType;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.IndexDefinitionType;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.LogicalTypeUtils;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexAccessMode;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexDescriptor;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexInfo;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexStorageInfo;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableSource;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableSource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Test-only node and relationship tables held in memory and served through {@link NodeTableSource}
 * and {@link RelTableSource}, so the scan, extend, and primary-key lookup operators run over them
 * unchanged. Nothing here reads or writes native-format bytes.
 *
 * <pre>{@code
 * InMemoryTables tables =
 *     InMemoryTables.builder(schema)
 *         .column("Person", "id", 1L, 2L, 3L)
 *         .column("Person", "name", "Ada", null, "Cy")
 *         .edge("Knows", 0, 1, 2020L)
 *         .edge("Knows", 1, 2, null)
 *         .build();
 * }</pre>
 *
 * <p>Node offsets are the column positions. Edge {@code e} of a relationship table's edge list has
 * relationship offset {@code e} and lists its property values in declaration order; deleted rows
 * and edges keep their offsets and are skipped by every read, as committed deletions are natively.
 * The {@code _PK} index is built in this process and discloses {@link IndexAccessMode#REBUILT};
 * {@link Builder#withoutPrimaryKeyIndex} discloses {@link IndexAccessMode#SCAN} instead.
 *
 * <p>{@link Builder#build()} validates everything before any table is published and fails with
 * {@link IllegalArgumentException} on data a native database cannot hold.
 *
 * <p>Nested node properties ({@code LIST}, {@code ARRAY}, {@code STRUCT}, {@code MAP}, {@code
 * UNION}) take values in the {@code NestedTestValues} representation and need a catalog declaring
 * their complete type, for example through {@link TestCatalog#property(String, LogicalType)}. They
 * are frozen into native stores under a governor and scope private to these tables; {@link
 * #close()} releases them, and scans of a closed nested column fail. Tables without nested columns
 * hold heap arrays only and need no close. Relationship properties stay scalar.
 */
public final class InMemoryTables implements AutoCloseable {

  private static final String REBUILT_REASON = "rebuilt in this process from in-memory test rows";
  private static final String SCAN_REASON =
      "the in-memory table was built without a primary-key index";

  private final CatalogSnapshot catalog;
  private final Map<Long, InMemoryNodeTable> nodeTables;
  private final Map<Long, List<InMemoryRelTable>> relTables;
  private final Map<String, Long> idsByName;
  private final NestedStorage nestedStorage;

  private InMemoryTables(
      CatalogSnapshot catalog,
      Map<Long, InMemoryNodeTable> nodeTables,
      Map<Long, List<InMemoryRelTable>> relTables,
      Map<String, Long> idsByName,
      NestedStorage nestedStorage) {
    this.catalog = catalog;
    this.nodeTables = nodeTables;
    this.relTables = relTables;
    this.idsByName = idsByName;
    this.nestedStorage = nestedStorage;
  }

  /**
   * {@code catalog} with the node property {@code table.property} declared as the complete {@code
   * type}; every other entry is unchanged. Only for catalog-only types that {@link TestCatalog}
   * refuses because the native node scan does not decode them, such as {@code UUID} or a {@code
   * UNION} with a {@code NODE} member, which binder tests declare to reach their unsupported-type
   * diagnostics; every decodable type is declared directly in the {@link TestCatalog}.
   */
  public static CatalogSnapshot withPropertyType(
      CatalogSnapshot catalog, String table, String property, LogicalType type) {
    LogicalTypeFrame frame =
        new LogicalTypeFrame(
            type.id().nativeCode(),
            type.physicalType().nativeCode(),
            SerializedLogicalType.CATEGORY_INTERNAL,
            type);
    CatalogSet tables = catalog.catalog().tables();
    List<CatalogEntry> entries = new ArrayList<>();
    boolean found = false;
    for (CatalogEntry entry : tables.entries()) {
      if (CatalogNames.fold(entry.name()).equals(CatalogNames.fold(table))
          && entry.payload() instanceof CatalogEntry.NodeTablePayload payload) {
        CatalogEntry.PropertyCollection properties = payload.properties();
        List<CatalogEntry.PropertyDefinition> definitions = new ArrayList<>();
        for (CatalogEntry.PropertyDefinition definition : properties.definitions()) {
          if (CatalogNames.fold(definition.name()).equals(CatalogNames.fold(property))) {
            definition =
                new CatalogEntry.PropertyDefinition(
                    definition.propertyId(),
                    definition.name(),
                    frame,
                    definition.defaultExpression());
            found = true;
          }
          definitions.add(definition);
        }
        CatalogEntry.NodeTablePayload retyped =
            new CatalogEntry.NodeTablePayload(
                "",
                new CatalogEntry.PropertyCollection(
                    properties.nextColumnId(),
                    properties.nextPropertyId(),
                    definitions,
                    properties.propertyIdToColumnId()),
                payload.primaryKeyName(),
                payload.sortedByProperties(),
                payload.csr(),
                payload.csrChangeEpoch(),
                payload.storage(),
                payload.storageFormatCode(),
                payload.partitioning(),
                payload.partitionChild());
        entry =
            new CatalogEntry(
                entry.nativeTag(),
                entry.kind(),
                entry.name(),
                entry.oid(),
                entry.hasParent(),
                entry.sourceOffset(),
                retyped);
      }
      entries.add(entry);
    }
    if (!found) {
      throw new IllegalArgumentException(table + " is not a node table with property " + property);
    }
    Catalog old = catalog.catalog();
    Catalog retyped =
        new Catalog(
            new CatalogSet(tables.name(), tables.nextOid(), entries),
            old.sequences(),
            old.functions(),
            old.types(),
            old.indexes(),
            old.macros(),
            old.internalTables(),
            old.internalSequences(),
            old.internalFunctions(),
            old.graphs(),
            old.consumedBytes());
    return new CatalogSnapshot(
        retyped, new CatalogVersion(catalog.version().databaseId(), sha256(entries)));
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

  /**
   * Releases the native stores of every nested column; scans of them then fail. Idempotent, and a
   * no-op for tables without nested columns.
   */
  @Override
  public void close() {
    if (nestedStorage != null) {
      nestedStorage.close(nodeTables.values());
    }
  }

  /** The native bytes held by nested column stores; zero after {@link #close()}. */
  public long nestedStoreBytes() {
    long total = 0;
    for (InMemoryNodeTable table : nodeTables.values()) {
      for (int column = 0; column < table.columnCount(); column++) {
        total += table.column(column).nativeBytes();
      }
    }
    return total;
  }

  /** The private governor and scope of nested column stores, created on the first nested column. */
  private static final class NestedStorage {
    private final MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    private final MemoryScope scope =
        MemoryScope.create("in-memory-nested-stores", ScopeRole.QUERY);
    private boolean closed;

    synchronized void close(Iterable<InMemoryNodeTable> tables) {
      if (closed) {
        return;
      }
      closed = true;
      for (InMemoryNodeTable table : tables) {
        for (int column = 0; column < table.columnCount(); column++) {
          table.column(column).close();
        }
      }
      scope.close();
      governor.close();
    }

    /** Releases stores frozen before a failed build. */
    synchronized void abandon(List<InMemoryColumn> frozen) {
      closed = true;
      for (InMemoryColumn column : frozen) {
        column.close();
      }
      scope.close();
      governor.close();
    }
  }

  /** A builder over the tables of {@code catalog}. */
  public static Builder builder(CatalogSnapshot catalog) {
    return new Builder(catalog);
  }

  /** A builder over the tables {@code schema} declares. */
  public static Builder builder(TestCatalog schema) {
    return new Builder(schema.build());
  }

  /** The catalog snapshot the tables were built for. */
  public CatalogSnapshot catalog() {
    return catalog;
  }

  /** The node tables by table ID. */
  public Map<Long, NodeTableSource> nodeTables() {
    return Map.copyOf(nodeTables);
  }

  /** The inner relationship tables of each relationship group, by group ID. */
  public Map<Long, List<RelTableSource>> relTables() {
    Map<Long, List<RelTableSource>> out = new HashMap<>();
    for (Map.Entry<Long, List<InMemoryRelTable>> group : relTables.entrySet()) {
      out.put(group.getKey(), List.copyOf(group.getValue()));
    }
    return Map.copyOf(out);
  }

  /** The node table named {@code name}. */
  public NodeTableSource nodeTable(String name) {
    InMemoryNodeTable table = nodeTables.get(idOf(name));
    if (table == null) {
      throw new IllegalArgumentException(name + " is not a node table");
    }
    return table;
  }

  /** The inner table of the relationship table named {@code name}. */
  public RelTableSource relTable(String name) {
    List<InMemoryRelTable> group = relTables.get(idOf(name));
    if (group == null) {
      throw new IllegalArgumentException(name + " is not a relationship table");
    }
    return group.getFirst();
  }

  /**
   * One stored property value of a node table as the test declared it ({@code Long} for integer
   * types, {@code Double}, {@code Float}, {@code LocalDate}, {@code Boolean}, {@code String}, and
   * nested values as {@code NestedTestValues} reads them), or {@code null}; deleted rows keep their
   * values. For test-side statistics, never a hot path.
   */
  public Object value(String table, String property, long offset) {
    InMemoryNodeTable node = (InMemoryNodeTable) nodeTable(table);
    for (int column = 0; column < node.columnCount(); column++) {
      if (CatalogNames.fold(node.columnName(column)).equals(CatalogNames.fold(property))) {
        return node.column(column).value((int) offset);
      }
    }
    throw new IllegalArgumentException(table + " has no property " + property);
  }

  private long idOf(String name) {
    Long id = idsByName.get(CatalogNames.fold(name));
    if (id == null) {
      throw new IllegalArgumentException("no table " + name);
    }
    return id;
  }

  /** Collects columns, deletions, and edges; {@link #build()} validates and freezes them. */
  public static final class Builder {

    private final CatalogSnapshot catalog;
    private final Map<String, CatalogEntry> entries = new LinkedHashMap<>();
    private final Map<String, Map<String, Object[]>> columns = new HashMap<>();
    private final Map<String, List<Long>> deletedRows = new HashMap<>();
    private final Map<String, List<Object[]>> edges = new HashMap<>();
    private final Map<String, List<Integer>> deletedEdges = new HashMap<>();
    private final Map<String, Boolean> withoutIndex = new HashMap<>();
    private NestedStorage nestedStorage;
    private final List<InMemoryColumn> nestedColumns = new ArrayList<>();

    private Builder(CatalogSnapshot catalog) {
      this.catalog = catalog;
      for (CatalogEntry entry : catalog.catalog().tables().entries()) {
        entries.put(CatalogNames.fold(entry.name()), entry);
      }
    }

    /**
     * The values of one node property, one per row; {@code null} is a null value. Nested values use
     * the {@code NestedTestValues} representation; the outer array is copied now and the nested
     * values are frozen by {@link #build()}, after which the caller may change them freely.
     */
    public Builder column(String table, String property, Object... values) {
      CatalogEntry entry = nodeEntry(table);
      String key = CatalogNames.fold(property);
      if (!entry.payload().properties().definitionsByName().containsKey(key)) {
        throw new IllegalArgumentException("table " + table + " has no property " + property);
      }
      Map<String, Object[]> byProperty =
          columns.computeIfAbsent(CatalogNames.fold(table), ignored -> new HashMap<>());
      if (byProperty.put(key, values.clone()) != null) {
        throw new IllegalArgumentException(
            "table " + table + ": property " + property + " is given twice");
      }
      return this;
    }

    /** Marks node rows deleted: they keep their offsets and values but are never visible. */
    public Builder deleted(String table, long... offsets) {
      nodeEntry(table);
      List<Long> rows =
          deletedRows.computeIfAbsent(CatalogNames.fold(table), ignored -> new ArrayList<>());
      for (long offset : offsets) {
        rows.add(offset);
      }
      return this;
    }

    /** Appends one edge from source offset to destination offset with its property values. */
    public Builder edge(String rel, long src, long dst, Object... properties) {
      CatalogEntry entry = relEntry(rel);
      int declared = entry.payload().properties().definitions().size() - 1;
      if (properties.length != declared) {
        throw new IllegalArgumentException(
            "table "
                + rel
                + ": edge "
                + edges.getOrDefault(CatalogNames.fold(rel), List.of()).size()
                + " lists "
                + properties.length
                + " property values for "
                + declared
                + " properties");
      }
      Object[] edge = new Object[properties.length + 2];
      edge[0] = src;
      edge[1] = dst;
      System.arraycopy(properties, 0, edge, 2, properties.length);
      edges.computeIfAbsent(CatalogNames.fold(rel), ignored -> new ArrayList<>()).add(edge);
      return this;
    }

    /** Marks edges, by position in the edge list, deleted: they keep their relationship offsets. */
    public Builder deletedEdges(String rel, int... positions) {
      relEntry(rel);
      List<Integer> marks =
          deletedEdges.computeIfAbsent(CatalogNames.fold(rel), ignored -> new ArrayList<>());
      for (int position : positions) {
        marks.add(position);
      }
      return this;
    }

    /** Builds {@code table} without a primary-key index: its {@code _PK} discloses a scan. */
    public Builder withoutPrimaryKeyIndex(String table) {
      nodeEntry(table);
      withoutIndex.put(CatalogNames.fold(table), true);
      return this;
    }

    /**
     * Validates every table and freezes them; nothing is published on failure, and nested stores
     * frozen before the failure are released.
     */
    public InMemoryTables build() {
      try {
        Map<Long, InMemoryNodeTable> nodes = new LinkedHashMap<>();
        Map<String, Long> ids = new HashMap<>();
        for (CatalogEntry entry : entries.values()) {
          ids.put(CatalogNames.fold(entry.name()), entry.oid().value());
          if (entry.payload() instanceof CatalogEntry.NodeTablePayload payload) {
            nodes.put(entry.oid().value(), buildNode(entry, payload));
          }
        }
        Map<Long, List<InMemoryRelTable>> rels = new LinkedHashMap<>();
        for (CatalogEntry entry : entries.values()) {
          if (entry.payload() instanceof CatalogEntry.RelGroupPayload payload) {
            rels.put(entry.oid().value(), List.of(buildRel(entry, payload, nodes)));
          }
        }
        InMemoryTables tables = new InMemoryTables(catalog, nodes, rels, ids, nestedStorage);
        nestedStorage = null;
        nestedColumns.clear();
        return tables;
      } catch (RuntimeException | Error failure) {
        if (nestedStorage != null) {
          nestedStorage.abandon(nestedColumns);
          nestedStorage = null;
          nestedColumns.clear();
        }
        throw failure;
      }
    }

    /** Freezes one node property: nested types into a native store, others into heap arrays. */
    private InMemoryColumn freezeNodeColumn(
        String table, CatalogEntry.PropertyDefinition definition, Object[] values) {
      String where = "table " + table + " property " + definition.name();
      LogicalType type = definition.type().type();
      if (!InMemoryColumn.isNestedType(type.id())) {
        return InMemoryColumn.freeze(where, typeOf(table, definition), values);
      }
      if (nestedStorage == null) {
        nestedStorage = new NestedStorage();
      }
      InMemoryColumn column =
          InMemoryColumn.freezeNested(
              where, type, values, nestedStorage.governor, nestedStorage.scope);
      nestedColumns.add(column);
      return column;
    }

    private InMemoryNodeTable buildNode(CatalogEntry entry, CatalogEntry.NodeTablePayload payload) {
      String name = entry.name();
      Map<String, Object[]> given = columns.getOrDefault(CatalogNames.fold(name), Map.of());
      List<CatalogEntry.PropertyDefinition> definitions = payload.properties().definitions();
      int columnCount = definitions.size();
      long rows = -1;
      String firstProperty = null;
      for (CatalogEntry.PropertyDefinition definition : definitions) {
        Object[] values = given.get(CatalogNames.fold(definition.name()));
        if (values == null) {
          if (!given.isEmpty()) {
            throw new IllegalArgumentException(
                "table " + name + ": property " + definition.name() + " has no column");
          }
          continue;
        }
        if (rows < 0) {
          rows = values.length;
          firstProperty = definition.name();
        } else if (values.length != rows) {
          throw new IllegalArgumentException(
              "table "
                  + name
                  + ": column "
                  + definition.name()
                  + " has "
                  + values.length
                  + " rows but column "
                  + firstProperty
                  + " has "
                  + rows);
        }
      }
      int cardinality = (int) Math.max(rows, 0);
      String[] names = new String[columnCount];
      LogicalTypeFrame[] types = new LogicalTypeFrame[columnCount];
      InMemoryColumn[] frozen = new InMemoryColumn[columnCount];
      int primaryKeyColumn = -1;
      for (CatalogEntry.PropertyDefinition definition : definitions) {
        int columnId = payload.properties().columnIdOf(definition.propertyId());
        names[columnId] = definition.name();
        types[columnId] = definition.type();
        Object[] values = given.getOrDefault(CatalogNames.fold(definition.name()), new Object[0]);
        frozen[columnId] = freezeNodeColumn(name, definition, values);
        if (CatalogNames.fold(definition.name())
            .equals(CatalogNames.fold(payload.primaryKeyName()))) {
          primaryKeyColumn = columnId;
        }
      }
      if (primaryKeyColumn < 0) {
        throw new IllegalArgumentException(
            "table " + name + ": primary key " + payload.primaryKeyName() + " is not a property");
      }
      long[] deleted = new long[(cardinality + 63) >>> 6];
      for (long offset : deletedRows.getOrDefault(CatalogNames.fold(name), List.of())) {
        if (offset < 0 || offset >= cardinality) {
          throw new IllegalArgumentException(
              "table "
                  + name
                  + ": deleted row "
                  + offset
                  + " is outside its "
                  + cardinality
                  + " rows");
        }
        deleted[(int) (offset >>> 6)] |= 1L << offset;
      }
      int[] visible = new int[cardinality];
      int visibleCount = 0;
      for (int offset = 0; offset < cardinality; offset++) {
        if ((deleted[offset >>> 6] & (1L << offset)) == 0) {
          visible[visibleCount++] = offset;
        }
      }
      InMemoryColumn key = frozen[primaryKeyColumn];
      requireUniqueKeys(name, names[primaryKeyColumn], key, visible, visibleCount);
      boolean indexed = !withoutIndex.containsKey(CatalogNames.fold(name));
      LogicalTypeId keyType = key.type();
      if (indexed && !indexable(keyType)) {
        throw new IllegalArgumentException(
            "table "
                + name
                + ": primary key "
                + names[primaryKeyColumn]
                + " of type "
                + keyType
                + " has no in-memory index; build the table withoutPrimaryKeyIndex");
      }
      InMemoryPrimaryKey index =
          indexed ? InMemoryPrimaryKey.build(key, visible, visibleCount) : null;
      IndexDescriptor descriptor =
          primaryKeyDescriptor(
              name, entry.oid().value(), primaryKeyColumn, types[primaryKeyColumn], indexed);
      return new InMemoryNodeTable(
          name,
          entry.oid().value(),
          names,
          types,
          frozen,
          cardinality,
          deleted,
          primaryKeyColumn,
          index,
          descriptor);
    }

    private static void requireUniqueKeys(
        String table, String property, InMemoryColumn key, int[] visible, int count) {
      Map<Object, Integer> seen = new HashMap<>();
      for (int i = 0; i < count; i++) {
        int offset = visible[i];
        Object value = key.value(offset);
        if (value == null) {
          throw new IllegalArgumentException(
              "table " + table + ": primary key " + property + " is null at row offset " + offset);
        }
        Integer previous = seen.put(value, offset);
        if (previous != null) {
          throw new IllegalArgumentException(
              "table "
                  + table
                  + ": primary key "
                  + property
                  + " value "
                  + value
                  + " is duplicated at row offsets "
                  + previous
                  + " and "
                  + offset);
        }
      }
    }

    private InMemoryRelTable buildRel(
        CatalogEntry entry,
        CatalogEntry.RelGroupPayload payload,
        Map<Long, InMemoryNodeTable> nodes) {
      String name = entry.name();
      if (payload.relTableInfos().size() != 1) {
        throw new IllegalArgumentException(
            "table "
                + name
                + ": in-memory tables hold one inner table per relationship group, not "
                + payload.relTableInfos().size());
      }
      CatalogEntry.RelTableInfo info = payload.relTableInfos().getFirst();
      InMemoryNodeTable src = nodes.get(info.srcTableId());
      InMemoryNodeTable dst = nodes.get(info.dstTableId());
      if (src == null || dst == null) {
        throw new IllegalArgumentException(
            "table " + name + ": an endpoint is not a node table of the catalog");
      }
      List<CatalogEntry.PropertyDefinition> definitions = payload.properties().definitions();
      int columnCount = 1;
      for (CatalogEntry.PropertyDefinition definition : definitions) {
        columnCount =
            Math.max(columnCount, payload.properties().columnIdOf(definition.propertyId()) + 1);
      }
      List<Object[]> list = edges.getOrDefault(CatalogNames.fold(name), List.of());
      int edgeCount = list.size();
      long[] deleted = new long[(edgeCount + 63) >>> 6];
      for (int position : deletedEdges.getOrDefault(CatalogNames.fold(name), List.of())) {
        if (position < 0 || position >= edgeCount) {
          throw new IllegalArgumentException(
              "table "
                  + name
                  + ": deleted edge "
                  + position
                  + " is outside its "
                  + edgeCount
                  + " edges");
        }
        deleted[position >>> 6] |= 1L << position;
      }
      long[] srcOffsets = new long[edgeCount];
      long[] dstOffsets = new long[edgeCount];
      for (int e = 0; e < edgeCount; e++) {
        srcOffsets[e] = ((Number) list.get(e)[0]).longValue();
        dstOffsets[e] = ((Number) list.get(e)[1]).longValue();
        boolean live = (deleted[e >>> 6] & (1L << e)) == 0;
        requireEndpoint(name, e, "source", src, srcOffsets[e], live);
        requireEndpoint(name, e, "destination", dst, dstOffsets[e], live);
      }
      String[] names = new String[columnCount];
      LogicalTypeFrame[] types = new LogicalTypeFrame[columnCount];
      InMemoryColumn[] frozen = new InMemoryColumn[columnCount];
      names[0] = "NBR_ID";
      for (int k = 0; k < definitions.size(); k++) {
        CatalogEntry.PropertyDefinition definition = definitions.get(k);
        int columnId = payload.properties().columnIdOf(definition.propertyId());
        names[columnId] = definition.name();
        types[columnId] = definition.type();
        if (columnId < 2) {
          continue;
        }
        // Definition 0 is the implicit _ID; definition k's value follows the two endpoints.
        Object[] values = new Object[edgeCount];
        for (int e = 0; e < edgeCount; e++) {
          values[e] = list.get(e)[k + 1];
        }
        frozen[columnId] =
            InMemoryColumn.freeze(
                "table " + name + " property " + definition.name(),
                typeOf(name, definition),
                values);
      }
      // The neighbor-ID column has the internal-ID type of the _ID column.
      types[0] = types[1];
      Map<RelDirection, InMemoryRelTable.Adjacency> directions = new EnumMap<>(RelDirection.class);
      for (RelDirection direction : RelDirection.storedDirections(payload)) {
        boolean forward = direction == RelDirection.FWD;
        directions.put(
            direction,
            adjacency(
                direction,
                forward ? src : dst,
                forward ? dst : src,
                forward ? srcOffsets : dstOffsets,
                forward ? dstOffsets : srcOffsets));
      }
      return new InMemoryRelTable(
          name,
          info.relTableOid(),
          info.srcTableId(),
          info.dstTableId(),
          names,
          types,
          frozen,
          deleted,
          directions);
    }

    private static void requireEndpoint(
        String rel, int edge, String role, InMemoryNodeTable table, long offset, boolean live) {
      if (offset < 0 || offset >= table.cardinality()) {
        throw new IllegalArgumentException(
            "table "
                + rel
                + ": edge "
                + edge
                + " names "
                + role
                + " offset "
                + offset
                + " beyond the "
                + table.cardinality()
                + " rows of "
                + table.tableName());
      }
      if (live && !table.isVisible(offset)) {
        throw new IllegalArgumentException(
            "table "
                + rel
                + ": edge "
                + edge
                + " names "
                + role
                + " offset "
                + offset
                + ", a deleted row of "
                + table.tableName());
      }
    }

    /** The CSR of one direction: a stable counting sort of the edges by bound offset. */
    private static InMemoryRelTable.Adjacency adjacency(
        RelDirection direction,
        InMemoryNodeTable bound,
        InMemoryNodeTable neighbor,
        long[] boundOffsets,
        long[] neighborOffsets) {
      int boundRows = (int) bound.cardinality();
      long[] listStart = new long[boundRows + 1];
      for (long offset : boundOffsets) {
        listStart[(int) offset + 1]++;
      }
      for (int node = 0; node < boundRows; node++) {
        listStart[node + 1] += listStart[node];
      }
      long[] fill = listStart.clone();
      long[] neighbors = new long[boundOffsets.length];
      int[] edges = new int[boundOffsets.length];
      for (int e = 0; e < boundOffsets.length; e++) {
        int row = (int) fill[(int) boundOffsets[e]]++;
        neighbors[row] = neighborOffsets[e];
        edges[row] = e;
      }
      return new InMemoryRelTable.Adjacency(
          direction, bound.tableId(), neighbor.tableId(), boundRows, listStart, neighbors, edges);
    }

    private static LogicalType typeOf(String table, CatalogEntry.PropertyDefinition definition) {
      LogicalTypeId id = LogicalTypeUtils.logicalOrNull(definition.type().logicalCode());
      LogicalType type = id == null ? null : definition.type().type();
      if (type == null || InMemoryColumn.layoutOf(type) == null) {
        throw new IllegalArgumentException(
            "table "
                + table
                + ": property "
                + definition.name()
                + " has type "
                + definition.type()
                + ", which the native node scan does not decode");
      }
      return type;
    }

    private static boolean indexable(LogicalTypeId type) {
      return switch (type) {
        case INT64, INT32, INT16, INT8, UINT64, UINT32, UINT16, UINT8, DATE, STRING -> true;
        case ANY,
            NODE,
            REL,
            RECURSIVE_REL,
            SERIAL,
            INT128,
            TIMESTAMP,
            TIMESTAMP_SEC,
            TIMESTAMP_MS,
            TIMESTAMP_NS,
            TIMESTAMP_TZ,
            INTERVAL,
            DECIMAL,
            UINT128,
            BLOB,
            LIST,
            ARRAY,
            STRUCT,
            MAP,
            UNION,
            POINTER,
            UUID,
            JSON,
            INTERNAL_ID,
            BOOL,
            DOUBLE,
            FLOAT ->
            false;
      };
    }

    private static IndexDescriptor primaryKeyDescriptor(
        String table, long tableId, int columnId, LogicalTypeFrame type, boolean indexed) {
      IndexInfo info =
          new IndexInfo(
              InMemoryNodeTable.PRIMARY_KEY_INDEX,
              "HASH",
              tableId,
              List.of(columnId),
              List.of(type.physicalCode()),
              true,
              true);
      IndexAccessMode mode = indexed ? IndexAccessMode.REBUILT : IndexAccessMode.SCAN;
      String reason = indexed ? REBUILT_REASON : SCAN_REASON;
      return new IndexDescriptor(
          info,
          table,
          IndexConstraintType.PRIMARY,
          IndexDefinitionType.BUILTIN,
          type.logicalName(),
          type.physicalCode(),
          indexed,
          type.physicalCode() != LogicalTypeId.STRING.physicalType().nativeCode(),
          indexed,
          false,
          new IndexStorageInfo.Opaque("IN_MEMORY", new byte[0]),
          List.of(),
          mode,
          mode,
          indexed,
          false,
          false,
          0,
          indexed ? "" : SCAN_REASON,
          new IndexDescriptor.IndexAccessPath(
              mode, InMemoryNodeTable.PRIMARY_KEY_INDEX, reason, 0));
    }

    private CatalogEntry nodeEntry(String table) {
      CatalogEntry entry = entries.get(CatalogNames.fold(table));
      if (entry == null || !(entry.payload() instanceof CatalogEntry.NodeTablePayload)) {
        throw new IllegalArgumentException(table + " is not a node table of the catalog");
      }
      return entry;
    }

    private CatalogEntry relEntry(String rel) {
      CatalogEntry entry = entries.get(CatalogNames.fold(rel));
      if (entry == null || !(entry.payload() instanceof CatalogEntry.RelGroupPayload)) {
        throw new IllegalArgumentException(rel + " is not a relationship table of the catalog");
      }
      return entry;
    }
  }
}
