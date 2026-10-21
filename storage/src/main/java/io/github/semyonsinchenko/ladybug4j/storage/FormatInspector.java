package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.catalog.Catalog;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatReader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * The offline format inspector: validates one read-only database file in two phases and reports
 * everything the version-47 format confirms. Phase one validates the platform, the page-structured
 * file length, and the page-zero bounds. Phase two decodes the confirmed header fields and
 * validates every referenced page range against the declared and actual file geometry. When both
 * header ranges are present, the catalog and metadata sections decode through the stage-06 readers
 * and the report states the delivered scope as the F1 catalog/metadata slice on top of F0, with
 * explicit non-claims for column payloads, index content, and queries. With absent ranges the
 * report stays at F0 scope and the sections are reported as bounded opaque ranges.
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
  public static final String COMPATIBILITY_LEVEL = "F0";

  /** The delivered-scope statement when the catalog and metadata sections decoded. */
  public static final String F1_METADATA_SCOPE =
      "F1 catalog/metadata slice on F0: version-47 catalog sets, storage metadata, and page "
          + "ranges decode; column payloads, index content, WAL replay, and queries stay "
          + "unsupported";

  /** The delivered-scope statement when only the header and geometry validated. */
  public static final String F0_ONLY_SCOPE =
      "F0 only: header, geometry, and page references validated; catalog and metadata ranges "
          + "reported as bounded opaque content";

  /** The native compatibility target the reader was derived from. */
  public static final String NATIVE_TAG = "v0.21.1";

  private FormatInspector() {}

  /**
   * Inspects one database file read-only and returns the validated report. Refuses before opening
   * the file when pending WAL or shadow siblings exist (the W0 open-refusal contract): no decoded
   * content is exposed and nothing is mutated.
   */
  public static Report inspect(Path databaseFile) {
    PendingWalArtifacts.requireClean(databaseFile);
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
      if (!header.catalogPageRange().isAbsent() && !header.metadataPageRange().isAbsent()) {
        // The catalog/metadata readers lease only the header-declared ranges; data pages are
        // unreachable on this path by construction.
        catalog = CatalogReader.read(file, header);
        storageMetadata = StorageMetadataReader.read(file, header, catalog);
        deliveredScope = F1_METADATA_SCOPE;
        nodeScan = NodeScanReport.of(catalog, storageMetadata);
      }
      return new Report(
          COMPATIBILITY_LEVEL,
          NATIVE_TAG,
          header.storageVersion(),
          header.headerFormatVersion(),
          header.databaseIdString(),
          file.fileSizeBytes(),
          SystemConfig.PAGE_SIZE,
          file.filePageCount(),
          (long) header.dataFileNumPages() & 0xFFFFFFFFL,
          deliveredScope,
          opaqueRanges,
          catalog,
          storageMetadata,
          nodeScan);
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
      NodeScanReport nodeScan) {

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
        "node columns of clean v0.21.1 files: INT64/DATE/BOOL/STRING plus other fixed-width "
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
}
