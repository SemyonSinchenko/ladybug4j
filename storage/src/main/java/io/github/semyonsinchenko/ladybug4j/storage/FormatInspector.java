package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.catalog.Catalog;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatReader;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.CapabilityLevel;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.IndexType;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexAccessMode;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexDescriptor;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexStorageEntry;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexStorageInfo;
import io.github.semyonsinchenko.ladybug4j.storage.model.PageRange;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * The offline format inspector: validates one read-only database file in two phases and reports
 * everything the version-49 format confirms. Phase one validates the platform, the page-structured
 * file length, and the page-zero bounds. Phase two decodes the confirmed header fields and
 * validates every referenced page range against the declared and actual file geometry. When both
 * header ranges are present, the catalog and metadata sections decode through their readers and the
 * report states the delivered scope as the F1 catalog/metadata slice on top of F0, with an
 * additional metadata-only index-declaration section and explicit non-claims for column payloads,
 * index content, and queries. With absent ranges the report stays at F0 scope and the sections are
 * reported as bounded opaque ranges.
 *
 * <p>Inspection never mutates the file, never reads a column-payload page, never initializes query
 * execution, and never implies WAL/recovery support. Diagnostics are deterministic and distinguish
 * malformed input ({@link FormatException}) from unsupported formats ({@code
 * UnsupportedFormatException}) and platforms.
 *
 * <p>Lifetime: one inspection run ({@code EXECUTION_GLOBAL}); the report outlives it as immutable
 * metadata ({@code IMMUTABLE_PLAN}).
 */
public final class FormatInspector {

  /** The validated base compatibility level every report carries. */
  public static final String COMPATIBILITY_LEVEL = CapabilityLevel.F0.publishedName();

  /** The delivered-scope statement when the catalog and metadata sections decoded. */
  public static final String F1_METADATA_SCOPE =
      CapabilityLevel.F1.publishedName()
          + " catalog/metadata slice on "
          + CapabilityLevel.F0.publishedName()
          + ": version-49 catalog sets, storage metadata, and page "
          + "ranges decode; column payloads, index content, WAL replay, and queries stay "
          + "unsupported";

  /** The delivered-scope statement when only the header and geometry validated. */
  public static final String F0_ONLY_SCOPE =
      CapabilityLevel.F0.publishedName()
          + " only: header, geometry, and page references validated; catalog and metadata ranges "
          + "reported as bounded opaque content";

  private FormatInspector() {}

  /**
   * Inspects one database file read-only and returns the validated report. Refuses before opening
   * the file when pending WAL or shadow siblings exist (the W0 open-refusal contract): no decoded
   * content is exposed and nothing is mutated.
   */
  public static Report inspect(Path databaseFile) {
    try (PageFile file = PageFile.open(databaseFile)) {
      byte[] pageZero;
      try (PageFile.Lease lease = file.leaseHeaderPage()) {
        pageZero = lease.readPage(0);
      }
      DatabaseHeader header =
          DatabaseHeader.decode(FormatReader.over(pageZero, 0, DatabaseHeader.NATIVE_BYTE_WIDTH));
      if (header.dataFileNumPages() < 0
          || (long) header.dataFileNumPages() > file.filePageCount()) {
        throw new FormatException(
            "header declares "
                + (header.dataFileNumPages() & 0xFFFFFFFFL)
                + " data-file pages but the file holds "
                + file.filePageCount());
      }
      checkRangeFits(header.catalogPageRange(), "catalog", header, file);
      checkRangeFits(header.metadataPageRange(), "metadata", header, file);

      List<OpaqueRange> opaqueRanges = new ArrayList<>(2);
      addOpaqueRangeIfPresent(opaqueRanges, "catalog", header.catalogPageRange());
      addOpaqueRangeIfPresent(opaqueRanges, "metadata", header.metadataPageRange());
      Catalog catalog = null;
      StorageMetadata storageMetadata = null;
      String deliveredScope = F0_ONLY_SCOPE;
      NodeScanReport nodeScan = null;
      CsrScanReport csrScan = null;
      IndexReport indexReport = null;
      if (!header.catalogPageRange().isAbsent() && !header.metadataPageRange().isAbsent()) {
        // The catalog/metadata readers lease only the header-declared ranges; data pages are
        // unreachable on this path by construction.
        catalog = CatalogReader.read(file, header);
        storageMetadata = StorageMetadataReader.read(file, header, catalog);
        deliveredScope = F1_METADATA_SCOPE;
        nodeScan = NodeScanReport.of(catalog, storageMetadata);
        csrScan = CsrScanReport.of(catalog, storageMetadata);
        indexReport = IndexReport.of(catalog, storageMetadata);
      }
      return new Report(
          COMPATIBILITY_LEVEL,
          NativeFormat.NATIVE_TAG,
          header.storageVersion(),
          header.headerFormatVersion(),
          header.databaseIdString(),
          file.fileSizeBytes(),
          NativeFormat.PAGE_SIZE,
          file.filePageCount(),
          (long) header.dataFileNumPages() & 0xFFFFFFFFL,
          deliveredScope,
          opaqueRanges,
          catalog,
          storageMetadata,
          nodeScan,
          csrScan,
          indexReport);
    }
  }

  private static void addOpaqueRangeIfPresent(
      List<OpaqueRange> ranges, String role, PageRange range) {
    if (!range.isAbsent()) {
      ranges.add(new OpaqueRange(role, range));
    }
  }

  private static void checkRangeFits(
      PageRange range, String role, DatabaseHeader header, PageFile file) {
    if (range.isAbsent()) {
      return;
    }
    if (range.endPageExclusive() > header.dataFileNumPages()) {
      throw new FormatException(
          role
              + " range "
              + range
              + " leaves the header's "
              + (header.dataFileNumPages() & 0xFFFFFFFFL)
              + " data-file pages");
    }
    if (range.endPageExclusive() > file.filePageCount()) {
      throw new FormatException(
          role + " range " + range + " leaves the file's " + file.filePageCount() + " pages");
    }
  }

  /**
   * One validated inspection result. Field order here is the stable JSON field order of the
   * renderer; values are copies, so the report owns no buffers or leases.
   */
  public record Report(
      String compatibilityLevel,
      String nativeTag,
      long storageVersion,
      int headerFormatVersion,
      String databaseId,
      long fileSizeBytes,
      int pageSize,
      long filePageCount,
      long dataFileNumPages,
      String deliveredScope,
      List<OpaqueRange> opaqueRanges,
      Catalog catalog,
      StorageMetadata storageMetadata,
      NodeScanReport nodeScan,
      CsrScanReport csrScan,
      IndexReport indexReport) {

    public Report {
      opaqueRanges = List.copyOf(opaqueRanges);
    }

    /** Whether the catalog and storage metadata sections decoded into this report. */
    public boolean catalogDecoded() {
      return catalog != null && storageMetadata != null;
    }

    /** The opaque ranges ordered by role for deterministic rendering. */
    public List<OpaqueRange> opaqueRangesSorted() {
      return opaqueRanges.stream().sorted(Comparator.comparing(OpaqueRange::role)).toList();
    }
  }

  /**
   * The deterministic node-scan section of one report: the delivered scan scope, per-table codec
   * usage and geometry, and the support status. Derived purely from the decoded catalog and
   * metadata; no page is read.
   */
  public record NodeScanReport(String scope, List<TableScan> tables) {

    /** The delivered node-scan scope statement. */
    public static final String SCOPE =
        "node columns of clean v0.22.1 files: INT64/DATE/BOOL/STRING plus other fixed-width "
            + "bodies under uncompressed, constant, integer bit-packing, and boolean bit-packing "
            + "codecs; no writes, CSR rows, local storage, nested columns, or index content";

    /** Builds the section from a decoded catalog and storage-metadata snapshot. */
    public static NodeScanReport of(Catalog catalog, StorageMetadata metadata) {
      List<TableScan> tables = new ArrayList<>();
      Map<Long, String> tableNames = new java.util.TreeMap<>();
      for (CatalogEntry entry : catalog.nodeTables()) {
        tableNames.put(entry.oid().value(), entry.name());
      }
      for (StorageMetadata.NodeTableStorage storage : metadata.nodeTables()) {
        String name = tableNames.getOrDefault(storage.tableId(), "table " + storage.tableId());
        long rows = 0;
        List<String> columns = new ArrayList<>();
        for (StorageMetadata.NodeGroupMetadata group : storage.nodeGroups()) {
          if (group.checkpointed() == null) {
            continue;
          }
          var body = group.checkpointed().body();
          rows +=
              body.chunks().isEmpty()
                  ? 0
                  : body.chunks().get(0).segments().stream()
                      .mapToLong(StorageMetadata.ColumnChunkData::numValues)
                      .sum();
          for (int columnId = 0; columnId < body.chunks().size(); columnId++) {
            StorageMetadata.ColumnChunk chunk = body.chunks().get(columnId);
            var codecs = new java.util.TreeSet<String>();
            for (StorageMetadata.ColumnChunkData segment : chunk.segments()) {
              codecs.add(Codecs.name(segment.metadata().compression().compressionCode()));
              if (segment.nullData() != null) {
                codecs.add(Codecs.name(segment.nullData().compression().compressionCode()));
              }
            }
            columns.add(columnId + ":" + String.join("/", codecs));
          }
        }
        tables.add(new TableScan(name, storage.nodeGroups().size(), rows, List.copyOf(columns)));
      }
      return new NodeScanReport(SCOPE, List.copyOf(tables));
    }

    /** One table's scan facts: geometry and the codec set per column. */
    public record TableScan(
        String tableName, int nodeGroups, long rows, List<String> columnCodecs) {

      public TableScan {
        columnCodecs = List.copyOf(columnCodecs);
      }
    }

    /** Whether any table carried scan facts. */
    public boolean isEmpty() {
      return tables.isEmpty();
    }
  }

  /**
   * The deterministic CSR section of one report: relationship groups, inner tables, stored
   * directions, node-group/header geometry, data rows, per-column codec sets, and the support
   * status. Derived purely from the decoded catalog and metadata; no data page is read.
   */
  public record CsrScanReport(String scope, String supportStatus, List<GroupScan> groups) {

    /** The delivered CSR inspection scope statement. */
    public static final String SCOPE =
        "directional CSR relationship metadata of clean v0.22.1 files: stored directions, "
            + "node-group and header geometry, data rows, and per-column codec sets; data pages, "
            + "writes, recovery, and query execution are not inspected";

    /** Builds the section from a decoded catalog and storage-metadata snapshot. */
    public static CsrScanReport of(Catalog catalog, StorageMetadata metadata) {
      Map<Long, CatalogEntry> entries = new java.util.TreeMap<>();
      for (CatalogEntry entry : catalog.relGroups()) {
        entries.put(entry.oid().value(), entry);
      }
      List<GroupScan> groups = new ArrayList<>();
      for (StorageMetadata.RelGroupStorage storage : metadata.relGroups()) {
        CatalogEntry entry = entries.get(storage.groupId());
        String name =
            entry == null ? "group " + Long.toUnsignedString(storage.groupId()) : entry.name();
        List<InnerScan> inners = new ArrayList<>();
        for (StorageMetadata.InnerRelStorage inner : storage.inners()) {
          List<DirectionScan> directions = new ArrayList<>();
          for (StorageMetadata.RelDirectionStorage direction : inner.directions()) {
            long headerValues = 0;
            long dataRows = 0;
            java.util.TreeMap<Integer, java.util.TreeSet<String>> codecs =
                new java.util.TreeMap<>();
            for (StorageMetadata.NodeGroupMetadata group : direction.nodeGroups()) {
              if (group.checkpointed() == null) {
                continue;
              }
              for (StorageMetadata.ColumnChunk offsetChunk :
                  group.checkpointed().csrOffsetChunks()) {
                for (StorageMetadata.ColumnChunkData segment : offsetChunk.segments()) {
                  headerValues = Math.addExact(headerValues, segment.numValues());
                }
              }
              var body = group.checkpointed().body();
              if (!body.chunks().isEmpty()) {
                for (StorageMetadata.ColumnChunkData segment : body.chunks().get(0).segments()) {
                  dataRows = Math.addExact(dataRows, segment.numValues());
                }
              }
              for (int columnId = 0; columnId < body.chunks().size(); columnId++) {
                java.util.TreeSet<String> columnCodecs =
                    codecs.computeIfAbsent(columnId, ignored -> new java.util.TreeSet<>());
                for (StorageMetadata.ColumnChunkData segment :
                    body.chunks().get(columnId).segments()) {
                  columnCodecs.add(Codecs.name(segment.metadata().compression().compressionCode()));
                  if (segment.nullData() != null) {
                    columnCodecs.add(
                        Codecs.name(segment.nullData().compression().compressionCode()));
                  }
                }
              }
            }
            List<String> columnCodecs = new ArrayList<>();
            for (Map.Entry<Integer, java.util.TreeSet<String>> column : codecs.entrySet()) {
              columnCodecs.add(column.getKey() + ":" + String.join("/", column.getValue()));
            }
            directions.add(
                new DirectionScan(
                    direction.direction().lowerName(),
                    direction.nodeGroups().size(),
                    headerValues,
                    dataRows,
                    List.copyOf(columnCodecs)));
          }
          inners.add(
              new InnerScan(
                  Long.toUnsignedString(inner.relTableId()),
                  Long.toUnsignedString(inner.srcTableId()),
                  Long.toUnsignedString(inner.dstTableId()),
                  List.copyOf(directions)));
        }
        groups.add(
            new GroupScan(name, Long.toUnsignedString(storage.groupId()), List.copyOf(inners)));
      }
      return new CsrScanReport(SCOPE, CsrGroup.SUPPORT.status().name(), List.copyOf(groups));
    }

    /** Whether any relationship group carried CSR facts. */
    public boolean isEmpty() {
      return groups.isEmpty();
    }

    /** One relationship group's inner tables. */
    public record GroupScan(String groupName, String groupId, List<InnerScan> inners) {
      public GroupScan {
        inners = List.copyOf(inners);
      }
    }

    /** One inner relationship table's stored directions. */
    public record InnerScan(
        String relTableId, String srcTableId, String dstTableId, List<DirectionScan> directions) {
      public InnerScan {
        directions = List.copyOf(directions);
      }
    }

    /** One stored direction's CSR geometry and codec sets. */
    public record DirectionScan(
        String direction,
        int nodeGroups,
        long headerValues,
        long dataRows,
        List<String> columnCodecs) {
      public DirectionScan {
        columnCodecs = List.copyOf(columnCodecs);
      }
    }
  }

  /**
   * A header-referenced page range whose payload is outside F0 scope. The role names what the
   * header declares the range is reserved for; the payload itself is undecoded opaque content.
   */
  public record OpaqueRange(String role, PageRange pages) {

    public OpaqueRange {
      role = role == null ? "unknown" : role;
    }

    public OpaqueRange(String role, int startPageIdx, int numPages) {
      this(role, new PageRange(startPageIdx, numPages));
    }

    /** Whether the range holds any pages. */
    public boolean isPresent() {
      return !pages.isAbsent();
    }
  }

  /**
   * The deterministic metadata-only index section: declarations, key types, storage forms and
   * entries, tree sizes, planned capability/access mode, and unsupported reasons. It is derived
   * from the catalog and storage metadata and never reads an index page.
   */
  public record IndexReport(String scope, List<IndexScan> indexes) {

    /** The delivered inspection scope statement. */
    public static final String SCOPE =
        "index declarations and bounded storage info of clean v0.22.1 files: key types, storage "
            + "entries/page ranges, tree sizes, planned capabilities, planned/effective access "
            + "modes, and unsupported reasons; no hash slot or ART tree page is decoded";

    public IndexReport {
      indexes = List.copyOf(indexes);
    }

    /** Builds the section without opening a {@link PageFile} or reading index content. */
    public static IndexReport of(Catalog catalog, StorageMetadata metadata) {
      List<IndexScan> scans = new ArrayList<>();
      for (IndexDescriptor descriptor : IndexMetadataReader.read(catalog, metadata)) {
        List<StorageEntryScan> entries = new ArrayList<>();
        for (IndexStorageEntry entry : descriptor.storageEntries()) {
          entries.add(
              new StorageEntryScan(
                  entry.component(),
                  entry.pageRange().isAbsent()
                      ? 0xFFFFFFFFL
                      : entry.pageRange().startPageIdx() & 0xFFFFFFFFL,
                  entry.pageRange().numPages(),
                  entry.sizeBytes()));
        }
        long treeSize =
            descriptor.storageInfo() instanceof IndexStorageInfo.Art art ? art.treeSize() : 0;
        int storageInfoBytes =
            switch (descriptor.storageInfo()) {
              case IndexStorageInfo.Hash ignored -> IndexType.HASH.storageInfoBytes();
              case IndexStorageInfo.Art ignored -> IndexType.ART.storageInfoBytes();
              case IndexStorageInfo.Opaque opaque -> opaque.bytes().length;
            };
        String capability =
            descriptor.plannedMode() == IndexAccessMode.NATIVE
                ? IndexCodes.indexType(descriptor.info().indexType()).capability().publishedName()
                : descriptor.plannedMode() == IndexAccessMode.REBUILT
                    ? CapabilityLevel.I0.publishedName()
                    : "SCAN";
        scans.add(
            new IndexScan(
                descriptor.tableName(),
                descriptor.info().name(),
                descriptor.info().indexType(),
                descriptor.keyType(),
                descriptor.primary(),
                descriptor.storageInfo().form(),
                storageInfoBytes,
                treeSize,
                List.copyOf(entries),
                capability,
                descriptor.plannedMode(),
                descriptor.effectiveMode(),
                descriptor.accessPath().reason(),
                descriptor.unavailableReason()));
      }
      return new IndexReport(SCOPE, List.copyOf(scans));
    }

    /** Whether any declaration was reported. */
    public boolean isEmpty() {
      return indexes.isEmpty();
    }

    /** One index declaration's inspectable facts. */
    public record IndexScan(
        String tableName,
        String indexName,
        String indexType,
        String keyType,
        boolean primary,
        String storageForm,
        int storageInfoBytes,
        long treeSize,
        List<StorageEntryScan> storageEntries,
        String capability,
        IndexAccessMode plannedMode,
        IndexAccessMode accessMode,
        String accessReason,
        String unsupportedReason) {
      public IndexScan {
        storageEntries = List.copyOf(storageEntries);
        accessReason = accessReason == null ? "" : accessReason;
        unsupportedReason = unsupportedReason == null ? "" : unsupportedReason;
      }
    }

    /** One storage entry/page range. */
    public record StorageEntryScan(
        String component, long startPageIdx, long numPages, long sizeBytes) {}
  }
}
