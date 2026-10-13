package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatReader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * The F0 core of the offline format inspector: validates one read-only database file in two phases
 * and reports everything confirmed by the version-47 format without decoding any payload.
 *
 * <p>Phase one validates the platform, the page-structured file length, and the page-zero bounds.
 * Only then does phase two decode the confirmed header fields and validate every referenced page
 * range against the declared and actual file geometry. Payloads outside F0 scope - the catalog and
 * metadata ranges - are reported as bounded opaque ranges with the role the header declares; their
 * content is never decoded, inferred, or labeled as catalog, table, index, or WAL data.
 *
 * <p>Inspection never mutates the file, initializes query execution, or implies WAL/recovery
 * support. Diagnostics are deterministic and distinguish malformed input ({@link FormatException})
 * from unsupported formats ({@code UnsupportedFormatException}) and platforms.
 *
 * <p>Lifetime: one inspection run ({@code EXECUTION_GLOBAL}); the report outlives it as immutable
 * metadata ({@code IMMUTABLE_PLAN}).
 */
public final class FormatInspector {

  /** The only compatibility level this inspector reports. */
  public static final String COMPATIBILITY_LEVEL = "F0";

  /** The native compatibility target the reader was derived from. */
  public static final String NATIVE_TAG = "v0.21.1";

  private FormatInspector() {}

  /** Inspects one database file read-only and returns the validated report. */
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
          opaqueRanges);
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
      List<OpaqueRange> opaqueRanges) {

    public Report {
      opaqueRanges = List.copyOf(opaqueRanges);
    }

    /** The opaque ranges ordered by role for deterministic rendering. */
    public List<OpaqueRange> opaqueRangesSorted() {
      return opaqueRanges.stream().sorted(Comparator.comparing(OpaqueRange::role)).toList();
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
