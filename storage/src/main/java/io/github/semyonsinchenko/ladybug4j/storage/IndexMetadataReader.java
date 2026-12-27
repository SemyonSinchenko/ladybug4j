package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.catalog.Catalog;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.catalog.LogicalTypeFrame;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.IndexConstraintType;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.IndexDefinitionType;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.IndexType;
import io.github.semyonsinchenko.ladybug4j.storage.StorageMetadata.NodeTableStorage;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexAccessMode;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexDescriptor;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexInfo;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexStorageEntry;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexStorageInfo;
import io.github.semyonsinchenko.ladybug4j.storage.model.PageRange;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Interprets the bounded storage-info buffers already decoded by {@link StorageMetadataReader} and
 * cross-validates the per-table declarations with the catalog index entries.
 *
 * <p>The metadata reader keeps every index buffer opaque; this reader is the first index step that
 * interprets exactly 8-byte {@code HASH} and 16-byte {@code ART} buffers. Unknown types and sizes
 * remain inspectable {@link IndexStorageInfo.Opaque} values. No index page is read here.
 *
 * <p>Native counterpart: the per-type {@code IndexStorageInfo::deserialize} and {@code
 * IndexCatalogEntry} cross-reference performed while native tables load their indexes. The catalog
 * entry's own name is the internal {@code <tableID>_<userName>} form, so matching uses table ID,
 * column/property IDs, and type; the user name comes from the catalog payload.
 *
 * <p>Lifetime: one decode run ({@code IMMUTABLE_PLAN}); the returned descriptors are immutable.
 */
public final class IndexMetadataReader {

  /** Assumed UTF-8 bytes per string key in rebuild estimates. */
  static final long ESTIMATED_STRING_KEY_BYTES = 32;

  /** Initial rebuild arrays and the bounded scan chunk that a rebuild holds besides its rows. */
  private static final long REBUILD_FIXED_BYTES =
      64L * 1024 + (long) IndexRebuilder.SCAN_BATCH_ROWS * 64;

  /** The published capability levels that gate native HASH and ART reads. */
  private static final String HASH_GATE = IndexType.HASH.capability().publishedName();

  private static final String ART_GATE = IndexType.ART.capability().publishedName();

  private IndexMetadataReader() {}

  /** Decodes and validates every index declaration with the shipped capability gates. */
  public static List<IndexDescriptor> read(Catalog catalog, StorageMetadata metadata) {
    return read(catalog, metadata, IndexCapabilities.defaults());
  }

  static List<IndexDescriptor> read(
      Catalog catalog, StorageMetadata metadata, IndexCapabilities capabilities) {
    if (catalog == null || metadata == null) {
      throw new IllegalArgumentException("catalog and metadata are required");
    }
    Map<Long, CatalogEntry> tableEntries = catalog.tableEntriesById();
    Map<Long, List<CatalogEntry>> catalogIndexes = catalogIndexesById(catalog);
    Set<CatalogEntry> matchedCatalogEntries = Collections.newSetFromMap(new IdentityHashMap<>());
    List<IndexDescriptor> descriptors = new ArrayList<>();
    for (NodeTableStorage table : metadata.nodeTables()) {
      CatalogEntry tableEntry = tableEntries.get(table.tableId());
      if (tableEntry == null) {
        throw new FormatException(
            "storage table " + unsigned(table.tableId()) + " has no catalog entry");
      }
      CatalogEntry.Payload payload = tableEntry.payload();
      if (!(payload instanceof CatalogEntry.NodeTablePayload nodePayload)) {
        throw new FormatException("catalog entry " + tableEntry.name() + " is not a node table");
      }
      TableColumns columns = TableColumns.of(nodePayload);
      Set<String> names = new HashSet<>();
      boolean sawPrimary = false;
      List<IndexDescriptor> tableDescriptors = new ArrayList<>();
      Map<IndexDescriptor, String> declarationLocations = new IdentityHashMap<>();
      for (StorageMetadata.IndexStorageInfo declaration : table.indexes()) {
        String location = declaration.sourceLocation();
        if (declaration.tableId() != table.tableId()) {
          throw new FormatException(
              location
                  + ": index "
                  + declaration.name()
                  + " declares table "
                  + unsigned(declaration.tableId())
                  + " inside the storage record for table "
                  + unsigned(table.tableId()));
        }
        IndexKeyEncoding keyType = null;
        int keyCode = -1;
        if (declaration.keyDataTypeCodes().size() == 1) {
          keyCode = declaration.keyDataTypeCodes().get(0);
          LogicalTypeFrame keyColumn =
              declaration.columnIds().size() == 1
                  ? columns.byColumnId().get(declaration.columnIds().get(0))
                  : null;
          keyType = IndexKeyEncoding.of(keyCode, IndexKeyEncoding.logicalCode(keyColumn));
        }
        if (!names.add(declaration.name())) {
          throw new FormatException(
              location
                  + ": table "
                  + tableEntry.name()
                  + " declares index "
                  + declaration.name()
                  + " twice");
        }
        if (declaration.primary()) {
          if (sawPrimary) {
            throw new FormatException(
                location
                    + ": table "
                    + tableEntry.name()
                    + " declares more than one primary index");
          }
          sawPrimary = true;
          if (!declaration.builtin()) {
            throw new FormatException(
                location + ": primary index " + declaration.name() + " is not builtin");
          }
        }
        if (declaration.columnIds().size() != declaration.keyDataTypeCodes().size()) {
          throw new FormatException(
              location
                  + ": index "
                  + declaration.name()
                  + " declares "
                  + declaration.columnIds().size()
                  + " columns but "
                  + declaration.keyDataTypeCodes().size()
                  + " key types");
        }
        if (!declaration.columnIds().isEmpty()) {
          for (int columnId : declaration.columnIds()) {
            LogicalTypeFrame columnType = columns.byColumnId().get(columnId);
            if (columnType == null) {
              throw new FormatException(
                  location
                      + ": index "
                      + declaration.name()
                      + " names column "
                      + columnId
                      + " absent from "
                      + tableEntry.name());
            }
            int metadataCode =
                declaration.keyDataTypeCodes().get(declaration.columnIds().indexOf(columnId));
            if (columnType.physicalCode() != metadataCode) {
              throw new FormatException(
                  location
                      + ": index "
                      + declaration.name()
                      + " key type code "
                      + metadataCode
                      + " disagrees with "
                      + tableEntry.name()
                      + " column "
                      + columnId
                      + " physical type "
                      + columnType.physicalCode());
            }
          }
        }
        boolean singleKey =
            declaration.columnIds().size() == 1 && declaration.keyDataTypeCodes().size() == 1;
        IndexKeyEncoding primaryKeyType = singleKey ? keyType : null;
        String keyTypeName = "COMPOSITE";
        if (singleKey) {
          LogicalTypeFrame columnType = columns.byColumnId().get(declaration.columnIds().get(0));
          keyTypeName = columnType == null ? keyType.displayName() : columnType.logicalName();
        }
        String type = declaration.indexType();
        IndexType nativeType = IndexCodes.indexType(type);
        boolean knownType = nativeType != null;
        boolean knownSingleKey = knownType && singleKey;

        IndexInfo info =
            new IndexInfo(
                declaration.name(),
                type,
                declaration.tableId(),
                declaration.columnIds(),
                declaration.keyDataTypeCodes(),
                declaration.primary(),
                declaration.builtin());
        IndexStorageInfo decoded;
        List<IndexStorageEntry> entries;
        boolean supportsEquality;
        boolean supportsRange;
        String unavailable = "";
        if (nativeType == IndexType.HASH
            && declaration.opaqueStorageBufferSize() == IndexType.HASH.storageInfoBytes()) {
          decoded = decodeHash(declaration.opaqueStorageBuffer());
          entries = hashEntries((IndexStorageInfo.Hash) decoded);
          supportsEquality =
              knownSingleKey && primaryKeyType != null && primaryKeyType.isSupported();
          supportsRange = false;
        } else if (nativeType == IndexType.ART
            && declaration.opaqueStorageBufferSize() == IndexType.ART.storageInfoBytes()) {
          decoded = decodeArt(declaration.opaqueStorageBuffer());
          entries = artEntries((IndexStorageInfo.Art) decoded);
          supportsEquality =
              knownSingleKey && primaryKeyType != null && primaryKeyType.isSupported();
          supportsRange = supportsEquality;
        } else if (nativeType == IndexType.ART) {
          // v0.22.1 art_index.cpp reads any size other than 16 bytes as the entry list a 0.17
          // index keeps until its tree is rewritten; that list is not decoded.
          decoded = new IndexStorageInfo.Opaque(type, declaration.opaqueStorageBuffer());
          entries = List.of();
          supportsEquality = false;
          supportsRange = false;
          unavailable =
              "legacy ART entry-list storage info ("
                  + declaration.opaqueStorageBufferSize()
                  + " bytes, not "
                  + IndexType.ART.storageInfoBytes()
                  + ") is unsupported";
        } else if (nativeType != null) {
          decoded = new IndexStorageInfo.Opaque(type, declaration.opaqueStorageBuffer());
          entries = List.of();
          supportsEquality = false;
          supportsRange = false;
          unavailable =
              type
                  + " storage info has "
                  + declaration.opaqueStorageBufferSize()
                  + " bytes; the established "
                  + nativeType.storageInfoBytes()
                  + "-byte layout is not present";
        } else {
          decoded = new IndexStorageInfo.Opaque(type, declaration.opaqueStorageBuffer());
          entries = List.of();
          supportsEquality = false;
          supportsRange = false;
          unavailable = "unsupported index type " + type;
        }

        IndexConstraintType constraint =
            declaration.primary()
                ? IndexConstraintType.PRIMARY
                : IndexConstraintType.SECONDARY_NON_UNIQUE;
        IndexDefinitionType definition =
            declaration.builtin() ? IndexDefinitionType.BUILTIN : IndexDefinitionType.EXTENSION;

        Planned planned =
            planned(
                type, declaration.primary(), primaryKeyType, definition, capabilities, unavailable);
        long estimate = rebuildEstimate(table.declaredCardinality(), type, primaryKeyType);
        boolean placeholder = !planned.selectable();
        if (placeholder) {
          supportsEquality = false;
          supportsRange = false;
        }
        String unavailableReason = placeholder ? planned.reason() : "";
        String accessReason = planned.reason();
        IndexDescriptor descriptor =
            new IndexDescriptor(
                info,
                tableEntry.name(),
                constraint,
                definition,
                keyTypeName,
                keyCode,
                primaryKeyType != null && primaryKeyType.isSupported(),
                primaryKeyType != null && primaryKeyType.isFixedWidth(),
                supportsEquality,
                supportsRange,
                decoded,
                entries,
                planned.mode(),
                IndexAccessMode.SCAN,
                planned.selectable(),
                placeholder,
                false,
                estimate,
                unavailableReason,
                new IndexDescriptor.IndexAccessPath(
                    IndexAccessMode.SCAN, info.name(), accessReason, estimate));
        tableDescriptors.add(descriptor);
        declarationLocations.put(descriptor, location);
      }

      // Every catalog declaration on this table must match exactly one per-table declaration.
      Set<IndexDescriptor> matchedDescriptors = new HashSet<>();
      List<CatalogEntry> catalogEntries = catalogIndexes.getOrDefault(table.tableId(), List.of());
      for (CatalogEntry catalogEntry : catalogEntries) {
        CatalogEntry.IndexPayload catalogIndex = (CatalogEntry.IndexPayload) catalogEntry.payload();
        String catalogLocation = catalogLocation(catalogEntry);
        List<Integer> propertyColumns = new ArrayList<>();
        boolean resolvable = true;
        for (int propertyId : catalogIndex.propertyIds()) {
          int columnId = nodePayload.properties().columnIdOf(propertyId);
          if (columnId < 0) {
            resolvable = false;
            break;
          }
          propertyColumns.add(columnId);
        }
        if (!resolvable) {
          throw new FormatException(
              catalogLocation
                  + ": catalog index "
                  + catalogIndex.indexName()
                  + " names a property absent from "
                  + tableEntry.name());
        }
        IndexDescriptor match = null;
        int matches = 0;
        for (IndexDescriptor descriptor : tableDescriptors) {
          if (descriptor.info().indexType().equalsIgnoreCase(catalogIndex.indexTypeName())
              && descriptor.info().columnIds().equals(propertyColumns)) {
            matches++;
            match = descriptor;
          }
        }
        if (matches != 1) {
          throw new FormatException(
              catalogLocation
                  + ": catalog index "
                  + catalogIndex.indexName()
                  + " ("
                  + catalogIndex.indexTypeName()
                  + " on columns "
                  + propertyColumns
                  + ") on "
                  + tableEntry.name()
                  + " matches "
                  + matches
                  + " per-table declarations (expected exactly one); per-table declarations: "
                  + describeDeclarations(tableDescriptors, declarationLocations));
        }
        String matchLocation = declarationLocations.get(match);
        if (!match.info().name().equals(catalogIndex.indexName())) {
          throw new FormatException(
              catalogLocation
                  + ": catalog index "
                  + catalogIndex.indexName()
                  + " user name differs from per-table "
                  + match.info().name()
                  + " at "
                  + matchLocation);
        }
        if (!matchedDescriptors.add(match)) {
          throw new FormatException(
              catalogLocation
                  + ": catalog index "
                  + catalogIndex.indexName()
                  + " duplicates another catalog declaration for per-table index "
                  + match.info().name()
                  + " at "
                  + matchLocation);
        }
        matchedCatalogEntries.add(catalogEntry);
      }
      if (!sawPrimary) {
        throw new FormatException(
            tableEntry.name() + " declares no primary index in its storage metadata");
      }
      for (IndexDescriptor descriptor : tableDescriptors) {
        if (!descriptor.info().primary() && !matchedDescriptors.contains(descriptor)) {
          throw new FormatException(
              declarationLocations.get(descriptor)
                  + ": "
                  + descriptor.info().name()
                  + " on "
                  + tableEntry.name()
                  + " has no catalog index declaration");
        }
        descriptors.add(descriptor);
      }
    }

    for (List<CatalogEntry> entries : catalogIndexes.values()) {
      for (CatalogEntry entry : entries) {
        if (!matchedCatalogEntries.contains(entry)) {
          CatalogEntry.IndexPayload payload = (CatalogEntry.IndexPayload) entry.payload();
          throw new FormatException(
              catalogLocation(entry)
                  + ": catalog index "
                  + payload.indexName()
                  + " on table "
                  + unsigned(payload.tableId())
                  + " has no per-table declaration");
        }
      }
    }
    return List.copyOf(descriptors);
  }

  private static IndexStorageInfo.Hash decodeHash(byte[] bytes) {
    // The 8-byte buffer carries two little-endian u32 page indices.
    int first = readU32(bytes, 0);
    int overflow = readU32(bytes, 4);
    return new IndexStorageInfo.Hash(first, overflow);
  }

  private static IndexStorageInfo.Art decodeArt(byte[] bytes) {
    int start = readU32(bytes, 0);
    int pages = readU32(bytes, 4);
    long size = readU64(bytes, 8);
    return new IndexStorageInfo.Art(start, pages, size);
  }

  private static int readU32(byte[] bytes, int offset) {
    return (bytes[offset] & 0xFF)
        | ((bytes[offset + 1] & 0xFF) << 8)
        | ((bytes[offset + 2] & 0xFF) << 16)
        | ((bytes[offset + 3] & 0xFF) << 24);
  }

  private static long readU64(byte[] bytes, int offset) {
    long value = 0;
    for (int i = 0; i < 8; i++) {
      value |= (bytes[offset + i] & 0xFFL) << (i * 8);
    }
    return value;
  }

  private static List<IndexStorageEntry> hashEntries(IndexStorageInfo.Hash hash) {
    if (hash.isEmpty()) {
      return List.of();
    }
    List<IndexStorageEntry> entries = new ArrayList<>(2);
    PageRange headers = hash.headerPages();
    entries.add(
        new IndexStorageEntry(
            "hash_index_headers", headers, (long) headers.numPages() * NativeFormat.PAGE_SIZE));
    if (hash.overflowHeaderPage() != NativeFormat.INVALID_PAGE_IDX) {
      entries.add(
          new IndexStorageEntry(
              "string_overflow_header",
              PageRange.exact(hash.overflowHeaderPage()),
              NativeFormat.PAGE_SIZE));
    }
    return List.copyOf(entries);
  }

  private static List<IndexStorageEntry> artEntries(IndexStorageInfo.Art art) {
    if (art.treeSize() == 0) {
      return List.of();
    }
    return List.of(new IndexStorageEntry("tree", art.treePages(), art.treeSize()));
  }

  private static Planned planned(
      String type,
      boolean primary,
      IndexKeyEncoding keyType,
      IndexDefinitionType definition,
      IndexCapabilities capabilities,
      String unavailable) {
    if (definition == IndexDefinitionType.EXTENSION) {
      return new Planned(IndexAccessMode.SCAN, false, "extension indexes are placeholders");
    }
    if (!unavailable.isEmpty()) {
      return new Planned(IndexAccessMode.SCAN, false, unavailable);
    }
    if (type.equals(IndexType.HASH.typeName()) && !primary) {
      return new Planned(
          IndexAccessMode.SCAN, false, "secondary HASH indexes are not in the accepted matrix");
    }
    if (keyType == null || !keyType.isSupported()) {
      return new Planned(
          IndexAccessMode.SCAN,
          false,
          "unsupported index key type " + (keyType == null ? "COMPOSITE" : keyType.displayName()));
    }
    if (type.equals(IndexType.HASH.typeName())) {
      if (keyType.supportsNativeHash() && capabilities.nativeHash()) {
        return new Planned(IndexAccessMode.NATIVE, true, HASH_GATE + " gate open");
      }
      if (keyType.supportsRebuild()) {
        String reason;
        if (keyType.supportsNativeHash()) {
          reason = HASH_GATE + " gate closed; rebuilt from committed node scan";
        } else if (keyType.isString()) {
          reason =
              "native STRING hash overflow layout is not established; rebuilt from committed"
                  + " node scan";
        } else {
          reason = "native HASH supports INT64 keys only; rebuilt from committed node scan";
        }
        return new Planned(IndexAccessMode.REBUILT, true, reason);
      }
      return new Planned(IndexAccessMode.SCAN, false, "hash key type is not rebuildable");
    }
    if (type.equals(IndexType.ART.typeName())) {
      if (keyType.supportsNativeArt() && capabilities.nativeArt()) {
        return new Planned(IndexAccessMode.NATIVE, true, ART_GATE + " gate open");
      }
      if (keyType.supportsRebuild()) {
        return new Planned(
            IndexAccessMode.REBUILT,
            true,
            ART_GATE + " gate closed; rebuilt from committed node scan");
      }
      return new Planned(IndexAccessMode.SCAN, false, "ART key type is not rebuildable");
    }
    return new Planned(IndexAccessMode.SCAN, false, "unsupported index type " + type);
  }

  /**
   * Peak governed bytes of a rebuild over {@code cardinality} rows, derived from the rebuild
   * structures. For fixed-width keys this is an upper bound; string keys assume {@link
   * #ESTIMATED_STRING_KEY_BYTES} UTF-8 bytes per key because no per-column byte total is decoded.
   *
   * <ul>
   *   <li>Hash: open addressing at load factor 0.7 doubles to at most {@code 2n/0.7} slots of 25
   *       bytes (hash 8, row 8, occupancy 1, key or string offset/length 8); a rehash briefly holds
   *       the old and new tables, about 107 bytes per row. String keys add an arena that may hold
   *       old and doubled copies during growth (3x the key bytes).
   *   <li>Ordered: key offset, key length, and row stores (16 bytes per entry) double to at most
   *       {@code 2n}, plus one store's old copy during growth; the encoded-key arena peaks at 3x
   *       its bytes; the merge sort adds two int arrays (8 bytes per row).
   * </ul>
   */
  static long rebuildEstimate(long cardinality, String indexType, IndexKeyEncoding keyType) {
    if (cardinality < 0 || keyType == null || !keyType.supportsRebuild()) {
      return 0;
    }
    long perRow;
    if (indexType.equals(IndexType.HASH.typeName())) {
      perRow = 108 + (keyType.isString() ? 3L * ESTIMATED_STRING_KEY_BYTES : 0);
    } else {
      long keyBytes = keyType.isString() ? ESTIMATED_STRING_KEY_BYTES + 1 : keyType.fixedWidth();
      perRow = 2 * 16 + 16 + 3 * keyBytes + 8;
    }
    try {
      return Math.addExact(Math.multiplyExact(cardinality, perRow), REBUILD_FIXED_BYTES);
    } catch (ArithmeticException overflow) {
      return Long.MAX_VALUE;
    }
  }

  private static Map<Long, List<CatalogEntry>> catalogIndexesById(Catalog catalog) {
    Map<Long, List<CatalogEntry>> map = new HashMap<>();
    for (CatalogEntry entry : catalog.indexes().entries()) {
      if (entry.payload() instanceof CatalogEntry.IndexPayload payload) {
        map.computeIfAbsent(payload.tableId(), ignored -> new ArrayList<>()).add(entry);
      }
    }
    return map;
  }

  private static String catalogLocation(CatalogEntry entry) {
    return "catalog index entry " + entry.name() + " at catalog offset " + entry.sourceOffset();
  }

  private static String describeDeclarations(
      List<IndexDescriptor> descriptors, Map<IndexDescriptor, String> locations) {
    StringBuilder out = new StringBuilder("[");
    for (int i = 0; i < descriptors.size(); i++) {
      IndexDescriptor descriptor = descriptors.get(i);
      if (i > 0) {
        out.append(", ");
      }
      out.append(descriptor.info().name())
          .append(' ')
          .append(descriptor.info().indexType())
          .append(" columns ")
          .append(descriptor.info().columnIds())
          .append(" at ")
          .append(locations.get(descriptor));
    }
    return out.append(']').toString();
  }

  private static String unsigned(long value) {
    return Long.toUnsignedString(value);
  }

  private record Planned(IndexAccessMode mode, boolean selectable, String reason) {}

  private record TableColumns(Map<Integer, LogicalTypeFrame> byColumnId) {
    static TableColumns of(CatalogEntry.NodeTablePayload payload) {
      Map<Integer, LogicalTypeFrame> columns = new HashMap<>();
      for (CatalogEntry.PropertyDefinition definition : payload.properties().definitions()) {
        int columnId = payload.properties().columnIdOf(definition.propertyId());
        if (columnId >= 0) {
          columns.put(columnId, definition.type());
        }
      }
      return new TableColumns(Map.copyOf(columns));
    }
  }
}
