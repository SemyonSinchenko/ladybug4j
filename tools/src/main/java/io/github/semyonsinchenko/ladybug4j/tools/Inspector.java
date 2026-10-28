package io.github.semyonsinchenko.ladybug4j.tools;

import io.github.semyonsinchenko.ladybug4j.catalog.Catalog;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSet;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.UnsupportedFormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.CapabilityLevel;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedPlatformException;
import io.github.semyonsinchenko.ladybug4j.storage.Codecs;
import io.github.semyonsinchenko.ladybug4j.storage.FormatInspector;
import io.github.semyonsinchenko.ladybug4j.storage.PendingWalArtifacts;
import io.github.semyonsinchenko.ladybug4j.storage.StorageMetadata;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.List;

/**
 * The offline database format inspector: validates one read-only file and renders a stable report.
 * It never writes, replays, recovers, or opens the database through the query engine, and it never
 * reports payload content beyond the validated header as anything but bounded opaque ranges.
 *
 * <p>Usage: {@code inspect <database-file> [--json]}. Exit codes: 0 success, 1 inspection failure,
 * 2 usage error. JSON rendering uses a fixed field order so repeated inspection of one file by the
 * same implementation produces byte-identical output; failures render the same deterministic
 * documents to stderr.
 *
 * <p>Lifetime: one inspection session ({@code EXECUTION_GLOBAL}).
 */
public final class Inspector {

  private Inspector() {}

  /** JVM entry point: {@code inspector <database-file> [--json]}. */
  public static void main(String[] args) {
    int exit = run(args, System.out, System.err);
    if (exit != 0) {
      System.exit(exit);
    }
  }

  /** Runs one inspection; returns the process exit code. */
  public static int run(String[] args, PrintStream out, PrintStream err) {
    boolean json = false;
    String file = null;
    for (String arg : args) {
      if (arg.equals("--json")) {
        json = true;
      } else if (arg.startsWith("-")) {
        return usage(err, json, "unknown option: " + arg);
      } else if (file == null) {
        file = arg;
      } else {
        return usage(err, json, "exactly one database file is expected");
      }
    }
    if (file == null) {
      return usage(err, json, "inspect <database-file> [--json]");
    }
    try {
      FormatInspector.Report report = FormatInspector.inspect(Path.of(file));
      out.print(json ? Json.render(report) : Human.render(report));
      return 0;
    } catch (UnsupportedFormatException failure) {
      renderFailure(err, json, "unsupported-format", failure.getMessage());
      return 1;
    } catch (FormatException failure) {
      renderFailure(err, json, "invalid-format", failure.getMessage());
      return 1;
    } catch (UnsupportedPlatformException failure) {
      renderFailure(err, json, "unsupported-platform", failure.getMessage());
      return 1;
    } catch (PendingWalArtifacts.PendingArtifactException failure) {
      renderFailure(err, json, "pending-write-artifacts", failure.getMessage());
      return 1;
    }
  }

  private static int usage(PrintStream err, boolean json, String message) {
    renderFailure(err, json, "usage", message);
    return 2;
  }

  private static void renderFailure(PrintStream err, boolean json, String kind, String message) {
    err.print(
        json
            ? "{\"error\": {\"kind\": \""
                + kind
                + "\", \"message\": \""
                + Json.escape(message)
                + "\"}}\n"
            : "inspect: " + kind + ": " + message + "\n");
  }

  /** Deterministic JSON rendering of one inspection report. */
  static final class Json {

    private Json() {}

    static String render(FormatInspector.Report report) {
      StringBuilder out = new StringBuilder();
      out.append("{\n");
      out.append("  \"compatibilityLevel\": \"")
          .append(Json.escape(report.compatibilityLevel()))
          .append("\",\n");
      out.append("  \"nativeTag\": \"").append(Json.escape(report.nativeTag())).append("\",\n");
      out.append("  \"storageVersion\": ").append(report.storageVersion()).append(",\n");
      out.append("  \"headerFormatVersion\": ").append(report.headerFormatVersion()).append(",\n");
      out.append("  \"databaseId\": \"").append(Json.escape(report.databaseId())).append("\",\n");
      out.append("  \"fileSizeBytes\": ").append(report.fileSizeBytes()).append(",\n");
      out.append("  \"pageSize\": ").append(report.pageSize()).append(",\n");
      out.append("  \"filePageCount\": ").append(report.filePageCount()).append(",\n");
      out.append("  \"dataFileNumPages\": ").append(report.dataFileNumPages()).append(",\n");
      out.append("  \"deliveredScope\": \"")
          .append(Json.escape(report.deliveredScope()))
          .append("\",\n");
      out.append("  \"opaqueRanges\": [\n");
      List<FormatInspector.OpaqueRange> ranges = report.opaqueRangesSorted();
      for (int i = 0; i < ranges.size(); i++) {
        FormatInspector.OpaqueRange range = ranges.get(i);
        out.append("    {\"role\": \"")
            .append(Json.escape(range.role()))
            .append("\", \"startPageIdx\": ")
            .append(range.pages().startPageIdx() & 0xFFFFFFFFL)
            .append(", \"numPages\": ")
            .append(range.pages().numPages())
            .append(", \"decoded\": ")
            .append(report.catalogDecoded());
        Long consumed = consumedBytesFor(report, range.role());
        if (consumed != null) {
          out.append(", \"consumedBytes\": ")
              .append(consumed)
              .append(", \"unverifiedTailBytes\": ")
              .append((long) range.pages().numPages() * NativeFormat.PAGE_SIZE - consumed);
        }
        out.append("}");
        out.append(i == ranges.size() - 1 ? "\n" : ",\n");
      }
      out.append("  ]\n");
      if (report.catalogDecoded()) {
        out.append("  ,\"catalog\": ").append(CatalogJson.render(report.catalog())).append("\n");
        out.append("  ,\"storageMetadata\": ")
            .append(MetadataJson.render(report.storageMetadata()))
            .append("\n");
        out.append("  ,\"nodeScan\": ").append(NodeScanJson.render(report.nodeScan())).append("\n");
        out.append("  ,\"csrScan\": ").append(CsrScanJson.render(report.csrScan())).append("\n");
        out.append("  ,\"indexes\": ").append(IndexJson.render(report.indexReport())).append("\n");
      } else {
        out.append("  ,\"catalog\": null\n");
        out.append("  ,\"storageMetadata\": null\n");
        out.append("  ,\"nodeScan\": null\n");
        out.append("  ,\"csrScan\": null\n");
        out.append("  ,\"indexes\": null\n");
      }
      out.append("}\n");
      return out.toString();
    }

    /**
     * The section bytes the decoder consumed for one decoded opaque range's role, or {@code null}
     * when the role did not decode.
     */
    private static Long consumedBytesFor(FormatInspector.Report report, String role) {
      if (!report.catalogDecoded()) {
        return null;
      }
      return switch (role) {
        case "catalog" -> report.catalog().consumedBytes();
        case "metadata" -> report.storageMetadata().consumedBytes();
        default -> null;
      };
    }

    /** Escapes one string for embedding in a JSON document. */
    static String escape(String value) {
      StringBuilder out = new StringBuilder();
      for (int i = 0; i < value.length(); i++) {
        char c = value.charAt(i);
        switch (c) {
          case '"' -> out.append("\\\"");
          case '\\' -> out.append("\\\\");
          case '\n' -> out.append("\\n");
          case '\r' -> out.append("\\r");
          case '\t' -> out.append("\\t");
          default -> {
            if (c < 0x20) {
              out.append(String.format("\\u%04x", (int) c));
            } else {
              out.append(c);
            }
          }
        }
      }
      return out.toString();
    }
  }

  /** Deterministic JSON rendering of the node-scan report section. */
  static final class NodeScanJson {

    private NodeScanJson() {}

    static String render(FormatInspector.NodeScanReport nodeScan) {
      if (nodeScan == null) {
        return "null";
      }
      StringBuilder out = new StringBuilder();
      out.append("{\n    \"scope\": \"").append(Json.escape(nodeScan.scope())).append("\",\n");
      out.append("    \"tables\": [");
      var tables = nodeScan.tables();
      for (int i = 0; i < tables.size(); i++) {
        FormatInspector.NodeScanReport.TableScan table = tables.get(i);
        out.append("\n      {\"tableName\": \"")
            .append(Json.escape(table.tableName()))
            .append("\", \"nodeGroups\": ")
            .append(table.nodeGroups())
            .append(", \"rows\": ")
            .append(table.rows())
            .append(", \"columnCodecs\": [");
        for (int c = 0; c < table.columnCodecs().size(); c++) {
          out.append("\"").append(Json.escape(table.columnCodecs().get(c))).append("\"");
          out.append(c == table.columnCodecs().size() - 1 ? "" : ", ");
        }
        out.append("]}");
        out.append(i == tables.size() - 1 ? "\n    " : ",");
      }
      out.append("]\n  }");
      return out.toString();
    }
  }

  /** Deterministic JSON rendering of the CSR relationship-scan report section. */
  static final class CsrScanJson {

    private CsrScanJson() {}

    static String render(FormatInspector.CsrScanReport csr) {
      if (csr == null) {
        return "null";
      }
      StringBuilder out = new StringBuilder();
      out.append("{\n    \"scope\": \"").append(Json.escape(csr.scope())).append("\",\n");
      out.append("    \"supportStatus\": \"")
          .append(Json.escape(csr.supportStatus()))
          .append("\",\n");
      out.append("    \"groups\": [");
      var groups = csr.groups();
      for (int g = 0; g < groups.size(); g++) {
        FormatInspector.CsrScanReport.GroupScan group = groups.get(g);
        out.append("\n      {\"groupName\": \"")
            .append(Json.escape(group.groupName()))
            .append("\", \"groupId\": \"")
            .append(Json.escape(group.groupId()))
            .append("\", \"inners\": [");
        var inners = group.inners();
        for (int i = 0; i < inners.size(); i++) {
          FormatInspector.CsrScanReport.InnerScan inner = inners.get(i);
          out.append("\n        {\"relTableId\": \"")
              .append(Json.escape(inner.relTableId()))
              .append("\", \"srcTableId\": \"")
              .append(Json.escape(inner.srcTableId()))
              .append("\", \"dstTableId\": \"")
              .append(Json.escape(inner.dstTableId()))
              .append("\", \"directions\": [");
          var directions = inner.directions();
          for (int d = 0; d < directions.size(); d++) {
            FormatInspector.CsrScanReport.DirectionScan direction = directions.get(d);
            out.append("\n          {\"direction\": \"")
                .append(Json.escape(direction.direction()))
                .append("\", \"nodeGroups\": ")
                .append(direction.nodeGroups())
                .append(", \"headerValues\": ")
                .append(direction.headerValues())
                .append(", \"dataRows\": ")
                .append(direction.dataRows())
                .append(", \"columnCodecs\": [");
            for (int c = 0; c < direction.columnCodecs().size(); c++) {
              out.append("\"").append(Json.escape(direction.columnCodecs().get(c))).append("\"");
              out.append(c == direction.columnCodecs().size() - 1 ? "" : ", ");
            }
            out.append("]}");
            out.append(d == directions.size() - 1 ? "\n          " : ",");
          }
          out.append("]}");
          out.append(i == inners.size() - 1 ? "\n        " : ",");
        }
        out.append("]}");
        out.append(g == groups.size() - 1 ? "\n    " : ",");
      }
      out.append("]\n  }");
      return out.toString();
    }
  }

  /** Deterministic JSON rendering of the metadata-only index section. */
  static final class IndexJson {

    private IndexJson() {}

    static String render(FormatInspector.IndexReport report) {
      if (report == null) {
        return "null";
      }
      StringBuilder out = new StringBuilder();
      out.append("{\n    \"scope\": \"").append(Json.escape(report.scope())).append("\",\n");
      out.append("    \"indexes\": [");
      for (int i = 0; i < report.indexes().size(); i++) {
        FormatInspector.IndexReport.IndexScan index = report.indexes().get(i);
        out.append("\n      {\"tableName\": \"")
            .append(Json.escape(index.tableName()))
            .append("\", \"indexName\": \"")
            .append(Json.escape(index.indexName()))
            .append("\", \"indexType\": \"")
            .append(Json.escape(index.indexType()))
            .append("\", \"keyType\": \"")
            .append(Json.escape(index.keyType()))
            .append("\", \"primary\": ")
            .append(index.primary())
            .append(", \"storageForm\": \"")
            .append(Json.escape(index.storageForm()))
            .append("\", \"storageInfoBytes\": ")
            .append(index.storageInfoBytes())
            .append(", \"treeSize\": ")
            .append(index.treeSize())
            .append(", \"storageEntries\": [");
        for (int e = 0; e < index.storageEntries().size(); e++) {
          FormatInspector.IndexReport.StorageEntryScan entry = index.storageEntries().get(e);
          out.append("{\"component\": \"")
              .append(Json.escape(entry.component()))
              .append("\", \"startPageIdx\": ")
              .append(entry.startPageIdx())
              .append(", \"numPages\": ")
              .append(entry.numPages())
              .append(", \"sizeBytes\": ")
              .append(entry.sizeBytes())
              .append("}");
          out.append(e == index.storageEntries().size() - 1 ? "" : ", ");
        }
        out.append("], \"capability\": \"")
            .append(Json.escape(index.capability()))
            .append("\", \"plannedMode\": \"")
            .append(index.plannedMode().name())
            .append("\", \"accessMode\": \"")
            .append(index.accessMode().name())
            .append("\", \"accessReason\": \"")
            .append(Json.escape(index.accessReason()))
            .append("\", \"unsupportedReason\": \"")
            .append(Json.escape(index.unsupportedReason()))
            .append("\"}");
        out.append(i == report.indexes().size() - 1 ? "\n    " : ",");
      }
      out.append("]\n  }");
      return out.toString();
    }
  }

  /** Human-readable rendering of one inspection report. */
  static final class Human {

    private Human() {}

    static String render(FormatInspector.Report report) {
      StringBuilder out = new StringBuilder();
      out.append("ladybug4j format inspection\n");
      out.append("  compatibility:      ")
          .append(report.compatibilityLevel())
          .append(" (native tag ")
          .append(report.nativeTag())
          .append(")\n");
      out.append("  storage version:    ").append(report.storageVersion()).append("\n");
      out.append("  header format:      ").append(report.headerFormatVersion()).append("\n");
      out.append("  database id:        ").append(report.databaseId()).append("\n");
      out.append("  file size:          ").append(report.fileSizeBytes()).append(" bytes\n");
      out.append("  page size:          ").append(report.pageSize()).append(" bytes\n");
      out.append("  file pages:         ").append(report.filePageCount()).append("\n");
      out.append("  data file pages:    ").append(report.dataFileNumPages()).append("\n");
      out.append("  delivered scope:    ").append(report.deliveredScope()).append("\n");
      if (report.catalogDecoded()) {
        out.append("  catalog sets:       ")
            .append(Human.catalogSets(report.catalog()))
            .append("\n");
        Human.appendCatalogEntries(out, report.catalog());
        out.append("  storage metadata:   ")
            .append(Human.storageMetadata(report.storageMetadata()))
            .append("\n");
        Human.appendStorageDetails(out, report.storageMetadata());
        Human.appendNodeScan(out, report.nodeScan());
        Human.appendCsrScan(out, report.csrScan());
        Human.appendIndexScan(out, report.indexReport());
      }
      out.append("  opaque ranges:      ");
      List<FormatInspector.OpaqueRange> ranges = report.opaqueRangesSorted();
      if (ranges.isEmpty()) {
        out.append("none\n");
      } else {
        out.append("\n");
        for (FormatInspector.OpaqueRange range : ranges) {
          out.append("    ")
              .append(range.role())
              .append(" pages ")
              .append(range.pages().startPageIdx() & 0xFFFFFFFFL)
              .append("..")
              .append(range.pages().endPageExclusive() - 1)
              .append(
                  report.catalogDecoded()
                      ? " (decoded)"
                      : " (undecoded, outside " + CapabilityLevel.F0.publishedName() + " scope)")
              .append("\n");
        }
      }
      return out.toString();
    }

    private static void appendNodeScan(StringBuilder out, FormatInspector.NodeScanReport nodeScan) {
      if (nodeScan == null) {
        return;
      }
      out.append("  node scan:          ").append(nodeScan.scope()).append("\n");
      for (FormatInspector.NodeScanReport.TableScan table : nodeScan.tables()) {
        out.append("    ")
            .append(table.tableName())
            .append(": node groups ")
            .append(table.nodeGroups())
            .append(", rows ")
            .append(table.rows())
            .append(", codecs ")
            .append(table.columnCodecs())
            .append("\n");
      }
    }

    private static void appendIndexScan(StringBuilder out, FormatInspector.IndexReport report) {
      if (report == null) {
        return;
      }
      out.append("  indexes:            ").append(report.scope()).append("\n");
      for (FormatInspector.IndexReport.IndexScan index : report.indexes()) {
        out.append("    ")
            .append(index.tableName())
            .append(".")
            .append(index.indexName())
            .append(": type ")
            .append(index.indexType())
            .append(", key ")
            .append(index.keyType())
            .append(", storage ")
            .append(index.storageForm())
            .append(", capability ")
            .append(index.capability())
            .append(", planned ")
            .append(index.plannedMode().name())
            .append(", access ")
            .append(index.accessMode().name());
        if (index.treeSize() > 0) {
          out.append(", tree size ").append(index.treeSize());
        }
        if (!index.storageEntries().isEmpty()) {
          out.append(", storage entries [");
          for (int e = 0; e < index.storageEntries().size(); e++) {
            FormatInspector.IndexReport.StorageEntryScan entry = index.storageEntries().get(e);
            if (e > 0) {
              out.append("; ");
            }
            out.append(entry.component()).append(' ');
            if (entry.numPages() == 0) {
              out.append("[invalid]");
            } else {
              out.append(entry.startPageIdx())
                  .append("..")
                  .append(entry.startPageIdx() + entry.numPages());
            }
            out.append(" (").append(entry.sizeBytes()).append(" B)");
          }
          out.append(']');
        }
        if (!index.accessReason().isEmpty()) {
          out.append(", access reason ").append(index.accessReason());
        }
        if (!index.unsupportedReason().isEmpty()) {
          out.append(", unsupported ").append(index.unsupportedReason());
        }
        out.append("\n");
      }
    }

    private static void appendCsrScan(StringBuilder out, FormatInspector.CsrScanReport csr) {
      if (csr == null) {
        return;
      }
      out.append("  csr scan:           ").append(csr.scope()).append("\n");
      for (FormatInspector.CsrScanReport.GroupScan group : csr.groups()) {
        out.append("    group ")
            .append(group.groupName())
            .append(" (")
            .append(group.groupId())
            .append("):\n");
        for (FormatInspector.CsrScanReport.InnerScan inner : group.inners()) {
          out.append("      rel table ")
              .append(inner.relTableId())
              .append(" src ")
              .append(inner.srcTableId())
              .append(" dst ")
              .append(inner.dstTableId())
              .append("\n");
          for (FormatInspector.CsrScanReport.DirectionScan direction : inner.directions()) {
            out.append("        ")
                .append(direction.direction())
                .append(": node groups ")
                .append(direction.nodeGroups())
                .append(", header values ")
                .append(direction.headerValues())
                .append(", rows ")
                .append(direction.dataRows())
                .append(", codecs ")
                .append(direction.columnCodecs())
                .append("\n");
          }
        }
      }
    }

    private static String catalogSets(Catalog catalog) {
      StringBuilder out = new StringBuilder();
      var sets = catalog.sets();
      for (int i = 0; i < sets.size(); i++) {
        CatalogSet set = sets.get(i);
        if (i > 0) {
          out.append(", ");
        }
        out.append(set.name()).append("=").append(set.entryCount());
      }
      return out.toString();
    }

    private static String storageMetadata(StorageMetadata metadata) {
      return "node tables="
          + metadata.nodeTables().size()
          + ", rel groups="
          + metadata.relGroups().size()
          + ", page-manager free ranges="
          + metadata.pageManagerFreeRanges().size();
    }

    /**
     * One line per decoded entry, carrying the name, unsigned OID, kind, native tag, support
     * status, and the kind facts (primary key, types, direction, multiplicity, index declaration).
     */
    private static void appendCatalogEntries(StringBuilder out, Catalog catalog) {
      for (CatalogSet set : catalog.sets()) {
        if (set.entries().isEmpty()) {
          continue;
        }
        out.append("  catalog entries (").append(set.name()).append("):\n");
        for (CatalogEntry entry : set.entries()) {
          out.append("    ")
              .append(entry.name())
              .append(" oid ")
              .append(entry.oidString())
              .append(" [")
              .append(entry.kind())
              .append(" tag ")
              .append(entry.nativeTag())
              .append("] (")
              .append(entry.payload().supportNote())
              .append(")");
          switch (entry.payload()) {
            case CatalogEntry.NodeTablePayload node -> {
              out.append(" pk=").append(node.primaryKeyName()).append("; properties:");
              for (CatalogEntry.PropertyDefinition definition : node.properties().definitions()) {
                out.append(" ").append(definition.name()).append(" ").append(definition.type());
                if (!definition.type().isValueSupported()) {
                  out.append(" [value-unsupported]");
                }
              }
            }
            case CatalogEntry.RelGroupPayload rel -> {
              out.append(" direction=")
                  .append(rel.storageDirectionName())
                  .append(" multiplicity=")
                  .append(CatalogEntry.RelTableInfo.multiplicityName(rel.srcMultiplicityCode()))
                  .append("/")
                  .append(CatalogEntry.RelTableInfo.multiplicityName(rel.dstMultiplicityCode()))
                  .append("; inner tables:");
              for (CatalogEntry.RelTableInfo info : rel.relTableInfos()) {
                out.append(" ")
                    .append(Long.toUnsignedString(info.relTableOid()))
                    .append(" (")
                    .append(Long.toUnsignedString(info.srcTableId()))
                    .append("->")
                    .append(Long.toUnsignedString(info.dstTableId()))
                    .append(")");
              }
            }
            case CatalogEntry.IndexPayload index -> {
              out.append(" index type=")
                  .append(index.indexTypeName())
                  .append(" on table ")
                  .append(Long.toUnsignedString(index.tableId()))
                  .append(", properties ")
                  .append(index.propertyIds())
                  .append(", aux buffer ")
                  .append(index.auxBufferSize())
                  .append(" bytes");
            }
            case CatalogEntry.TypePayload type -> {
              out.append(" ")
                  .append(type.type())
                  .append(type.type().isValueSupported() ? "" : " [value-unsupported]");
            }
            case CatalogEntry.SequencePayload sequence -> {
              out.append(" current=")
                  .append(sequence.currVal())
                  .append(" increment=")
                  .append(sequence.increment())
                  .append(" bounds=[")
                  .append(sequence.minValue())
                  .append(", ")
                  .append(sequence.maxValue())
                  .append("] cycle=")
                  .append(sequence.cycle());
            }
            case CatalogEntry.MacroPayload macro -> {
              out.append(" ").append(macro.expression());
            }
            case CatalogEntry.GraphPayload graph -> {
              out.append(" isAnyGraph=").append(graph.isAnyGraph());
            }
          }
          out.append("\n");
        }
      }
    }

    /** Per-table storage facts: cardinality, index storage declarations, and column chunks. */
    private static void appendStorageDetails(StringBuilder out, StorageMetadata metadata) {
      for (StorageMetadata.NodeTableStorage nodeTable : metadata.nodeTables()) {
        out.append("    node table ")
            .append(Long.toUnsignedString(nodeTable.tableId()))
            .append(" at ")
            .append(nodeTable.sourceLocation())
            .append(": ")
            .append(nodeTable.nodeGroups().size())
            .append(" node group(s), cardinality ")
            .append(nodeTable.declaredCardinality())
            .append(", ")
            .append(nodeTable.stats().columnCount())
            .append(" column stats\n");
        for (StorageMetadata.IndexStorageInfo index : nodeTable.indexes()) {
          out.append("      index ")
              .append(index.name())
              .append(" (")
              .append(index.indexType())
              .append(") columns ")
              .append(index.columnIds())
              .append(index.primary() ? " primary" : "")
              .append(index.builtin() ? " builtin" : "")
              .append(", opaque buffer ")
              .append(index.opaqueStorageBufferSize())
              .append(" bytes\n");
        }
        for (StorageMetadata.NodeGroupMetadata group : nodeTable.nodeGroups()) {
          if (group.checkpointed() == null) {
            continue;
          }
          var chunks = group.checkpointed().body().chunks();
          for (int c = 0; c < chunks.size(); c++) {
            for (StorageMetadata.ColumnChunkData segment : chunks.get(c).segments()) {
              out.append("      chunk ")
                  .append(c)
                  .append(" ")
                  .append(segment.dataType())
                  .append(" pages ")
                  .append(segment.pageRange().startPageIdx() & 0xFFFFFFFFL)
                  .append("+")
                  .append(segment.pageRange().numPages())
                  .append(" values ")
                  .append(segment.numValues())
                  .append(" (")
                  .append(Codecs.name(segment.metadata().compression().compressionCode()))
                  .append(") at ")
                  .append(segment.sourceLocation())
                  .append("\n");
            }
          }
        }
      }
      for (StorageMetadata.RelGroupStorage relGroup : metadata.relGroups()) {
        out.append("    rel group ")
            .append(Long.toUnsignedString(relGroup.groupId()))
            .append(" at ")
            .append(relGroup.sourceLocation())
            .append(":\n");
        for (StorageMetadata.InnerRelStorage inner : relGroup.inners()) {
          out.append("      inner ")
              .append(Long.toUnsignedString(inner.relTableId()))
              .append(" (")
              .append(Long.toUnsignedString(inner.srcTableId()))
              .append("->")
              .append(Long.toUnsignedString(inner.dstTableId()))
              .append(")");
          for (StorageMetadata.RelDirectionStorage direction : inner.directions()) {
            out.append(" ")
                .append(direction.direction().lowerName())
                .append(" groups ")
                .append(direction.nodeGroups().size());
          }
          out.append("\n");
        }
      }
      out.append("    page manager: consumed ")
          .append(metadata.consumedBytes())
          .append(" bytes, ")
          .append(metadata.pageManagerFreeRanges().size())
          .append(" opaque free range(s)\n");
    }
  }

  /** Deterministic JSON rendering of one decoded catalog snapshot. */
  static final class CatalogJson {

    private CatalogJson() {}

    static String render(Catalog catalog) {
      StringBuilder out = new StringBuilder();
      out.append("{\n    \"sets\": [");
      var sets = catalog.sets();
      boolean first = true;
      for (CatalogSet set : sets) {
        if (!first) {
          out.append(",");
        }
        first = false;
        out.append(renderSet(set));
      }
      out.append("]\n  }");
      return out.toString();
    }

    private static String renderSet(CatalogSet set) {
      StringBuilder out = new StringBuilder();
      out.append("\n      {\"name\": \"")
          .append(Json.escape(set.name()))
          .append("\", \"nextOid\": \"")
          .append(Long.toUnsignedString(set.nextOid()))
          .append("\", \"internal\": ")
          .append(set.isInternal())
          .append(", \"entryCount\": ")
          .append(set.entryCount())
          .append(", \"entries\": [");
      var entries = set.entries();
      boolean first = true;
      for (CatalogEntry entry : entries) {
        if (!first) {
          out.append(", ");
        }
        first = false;
        out.append(renderEntry(entry).strip());
      }
      out.append("]}");
      return out.toString();
    }

    private static String renderEntry(CatalogEntry entry) {
      StringBuilder out = new StringBuilder();
      out.append("{\"tag\": ")
          .append(entry.nativeTag())
          .append(", \"kind\": \"")
          .append(entry.kind())
          .append("\", \"name\": \"")
          .append(Json.escape(entry.name()))
          .append("\", \"oid\": \"")
          .append(entry.oidString())
          .append("\", \"hasParent\": ")
          .append(entry.hasParent())
          .append(", \"offset\": ")
          .append(entry.sourceOffset())
          .append(", \"support\": \"")
          .append(Json.escape(entry.payload().supportNote()))
          .append("\"");
      switch (entry.payload()) {
        case CatalogEntry.NodeTablePayload node -> {
          out.append(", \"nodeTable\": {");
          out.append("\"primaryKey\": \"")
              .append(Json.escape(node.primaryKeyName()))
              .append("\", ");
          out.append("\"storage\": \"").append(Json.escape(node.storage())).append("\", ");
          out.append("\"storageFormat\": \"")
              .append(storageFormatName(node.storageFormatCode()))
              .append("\", ");
          out.append("\"csr\": ").append(node.csr()).append(", ");
          out.append("\"nextColumnId\": ").append(node.properties().nextColumnId()).append(", ");
          out.append("\"nextPropertyId\": ")
              .append(node.properties().nextPropertyId())
              .append(", ");
          out.append("\"partitioned\": ").append(node.partitioning() != null).append(", ");
          out.append("\"partitionChild\": ").append(node.partitionChild() != null).append(", ");
          out.append("\"properties\": [");
          var definitions = node.properties().definitions();
          for (int i = 0; i < definitions.size(); i++) {
            CatalogEntry.PropertyDefinition definition = definitions.get(i);
            out.append("{\"name\": \"")
                .append(Json.escape(definition.name()))
                .append("\", \"type\": \"")
                .append(definition.type())
                .append("\", \"category\": \"")
                .append(definition.type().categoryName())
                .append("\", \"valueSupported\": ")
                .append(definition.type().isValueSupported())
                .append(", \"propertyId\": ")
                .append(definition.propertyId())
                .append(", \"columnId\": ")
                .append(node.properties().columnIdOf(definition.propertyId()))
                .append(", \"default\": \"")
                .append(Json.escape(String.valueOf(definition.defaultExpression())))
                .append("\"}");
            out.append(i == definitions.size() - 1 ? "" : ", ");
          }
          out.append("]}");
        }
        case CatalogEntry.RelGroupPayload rel -> {
          out.append(", \"relGroup\": {");
          out.append("\"srcMultiplicity\": \"")
              .append(CatalogEntry.RelTableInfo.multiplicityName(rel.srcMultiplicityCode()))
              .append("\", ");
          out.append("\"dstMultiplicity\": \"")
              .append(CatalogEntry.RelTableInfo.multiplicityName(rel.dstMultiplicityCode()))
              .append("\", ");
          out.append("\"storageDirection\": \"").append(rel.storageDirectionName()).append("\", ");
          out.append("\"csrSortedByDest\": ").append(rel.csrSortedByDest()).append(", ");
          out.append("\"innerInfos\": [");
          var infos = rel.relTableInfos();
          for (int i = 0; i < infos.size(); i++) {
            CatalogEntry.RelTableInfo info = infos.get(i);
            out.append("{\"srcTableId\": \"")
                .append(Long.toUnsignedString(info.srcTableId()))
                .append("\", \"dstTableId\": \"")
                .append(Long.toUnsignedString(info.dstTableId()))
                .append("\", \"relTableOid\": \"")
                .append(Long.toUnsignedString(info.relTableOid()))
                .append("\"}");
            out.append(i == infos.size() - 1 ? "" : ", ");
          }
          out.append("]}");
        }
        case CatalogEntry.IndexPayload index -> {
          out.append(", \"index\": {\"indexType\": \"")
              .append(Json.escape(index.indexTypeName()))
              .append("\", \"tableId\": \"")
              .append(Long.toUnsignedString(index.tableId()))
              .append("\", \"propertyIds\": ")
              .append(index.propertyIds())
              .append(", \"auxBufferSize\": ")
              .append(index.auxBufferSize())
              .append("}");
        }
        case CatalogEntry.SequencePayload sequence -> {
          out.append(", \"sequence\": {\"usageCount\": ")
              .append(sequence.usageCount())
              .append(", \"currVal\": ")
              .append(sequence.currVal())
              .append(", \"increment\": ")
              .append(sequence.increment())
              .append(", \"startValue\": ")
              .append(sequence.startValue())
              .append(", \"minValue\": ")
              .append(sequence.minValue())
              .append(", \"maxValue\": ")
              .append(sequence.maxValue())
              .append(", \"cycle\": ")
              .append(sequence.cycle())
              .append("}");
        }
        case CatalogEntry.TypePayload type -> {
          out.append(", \"type\": \"")
              .append(type.type())
              .append("\", \"category\": \"")
              .append(type.type().categoryName())
              .append("\", \"valueSupported\": ")
              .append(type.type().isValueSupported());
        }
        case CatalogEntry.GraphPayload graph -> {
          out.append(", \"graph\": {\"isAnyGraph\": ").append(graph.isAnyGraph()).append("}");
        }
        case CatalogEntry.MacroPayload macro -> {
          out.append(", \"macro\": {\"raw\": \"")
              .append(Json.escape(String.valueOf(macro.expression())))
              .append("\"}");
        }
      }
      out.append("}");
      return out.toString();
    }

    private static String storageFormatName(int code) {
      return switch (code) {
        case 0 -> "NONE";
        case 1 -> "ICEBUG_DISK";
        default -> "FORMAT<" + code + ">";
      };
    }
  }

  /** Deterministic JSON rendering of one decoded storage-metadata snapshot. */
  static final class MetadataJson {

    private MetadataJson() {}

    static String render(StorageMetadata metadata) {
      StringBuilder out = new StringBuilder();
      out.append("{\n    \"nodeTables\": [\n");
      var nodeTables = metadata.nodeTables();
      for (int i = 0; i < nodeTables.size(); i++) {
        StorageMetadata.NodeTableStorage nodeTable = nodeTables.get(i);
        out.append("      {\"tableId\": \"")
            .append(Long.toUnsignedString(nodeTable.tableId()))
            .append("\", \"source\": \"")
            .append(Json.escape(nodeTable.sourceLocation()))
            .append("\", \"nodeGroupCount\": ")
            .append(nodeTable.nodeGroups().size())
            .append(", \"cardinality\": ")
            .append(nodeTable.declaredCardinality())
            .append(", \"columnStatCount\": ")
            .append(nodeTable.stats().columnCount());
        renderColumnChunks(out, nodeTable);
        out.append(", \"indexes\": [");
        var indexes = nodeTable.indexes();
        for (int j = 0; j < indexes.size(); j++) {
          StorageMetadata.IndexStorageInfo index = indexes.get(j);
          out.append("{\"name\": \"")
              .append(Json.escape(index.name()))
              .append("\", \"indexType\": \"")
              .append(Json.escape(index.indexType()))
              .append("\", \"columnIds\": ")
              .append(index.columnIds())
              .append(", \"keyDataTypeCodes\": ")
              .append(index.keyDataTypeCodes())
              .append(", \"primary\": ")
              .append(index.primary())
              .append(", \"builtin\": ")
              .append(index.builtin())
              .append(", \"opaqueStorageBufferSize\": ")
              .append(index.opaqueStorageBufferSize())
              .append("}");
          out.append(j == indexes.size() - 1 ? "" : ", ");
        }
        out.append("]}");
        out.append(i == nodeTables.size() - 1 ? "\n" : ",\n");
      }
      out.append("    ],\n    \"relGroups\": [\n");
      var relGroups = metadata.relGroups();
      for (int i = 0; i < relGroups.size(); i++) {
        StorageMetadata.RelGroupStorage relGroup = relGroups.get(i);
        out.append("      {\"groupId\": \"")
            .append(Long.toUnsignedString(relGroup.groupId()))
            .append("\", \"inners\": [");
        var inners = relGroup.inners();
        for (int j = 0; j < inners.size(); j++) {
          StorageMetadata.InnerRelStorage inner = inners.get(j);
          out.append("{\"srcTableId\": \"")
              .append(Long.toUnsignedString(inner.srcTableId()))
              .append("\", \"dstTableId\": \"")
              .append(Long.toUnsignedString(inner.dstTableId()))
              .append("\", \"relTableId\": \"")
              .append(Long.toUnsignedString(inner.relTableId()))
              .append("\", \"nextRelOffset\": \"")
              .append(Long.toUnsignedString(inner.nextRelOffset()))
              .append("\", \"directions\": [");
          var directions = inner.directions();
          for (int k = 0; k < directions.size(); k++) {
            StorageMetadata.RelDirectionStorage direction = directions.get(k);
            out.append("{\"direction\": \"")
                .append(direction.direction())
                .append("\", \"groups\": ")
                .append(direction.nodeGroups().size())
                .append("}");
            out.append(k == directions.size() - 1 ? "" : ", ");
          }
          out.append("]}");
          out.append(j == inners.size() - 1 ? "" : ", ");
        }
        out.append("]}");
        out.append(i == relGroups.size() - 1 ? "\n" : ",\n");
      }
      out.append("    ],\n    \"pageManager\": {\"freeRangeCount\": ")
          .append(metadata.pageManagerFreeRanges().size())
          .append(", \"consumedAsOpaqueTail\": true}}");
      return out.toString();
    }

    /**
     * One flattened entry per column-chunk segment of every checkpointed node group: page range,
     * value count, compression name, and source location. Chunk payloads stay opaque.
     */
    private static void renderColumnChunks(
        StringBuilder out, StorageMetadata.NodeTableStorage nodeTable) {
      out.append(", \"columnChunks\": [");
      var groups = nodeTable.nodeGroups();
      boolean first = true;
      for (StorageMetadata.NodeGroupMetadata group : groups) {
        if (group.checkpointed() == null) {
          continue;
        }
        var chunks = group.checkpointed().body().chunks();
        for (int c = 0; c < chunks.size(); c++) {
          var segments = chunks.get(c).segments();
          for (int s = 0; s < segments.size(); s++) {
            StorageMetadata.ColumnChunkData segment = segments.get(s);
            if (!first) {
              out.append(", ");
            }
            first = false;
            out.append("{\"group\": ")
                .append(group.groupIndex())
                .append(", \"chunk\": ")
                .append(c)
                .append(", \"type\": \"")
                .append(segment.dataType())
                .append("\", \"startPageIdx\": ")
                .append(segment.pageRange().startPageIdx() & 0xFFFFFFFFL)
                .append(", \"numPages\": ")
                .append(segment.pageRange().numPages())
                .append(", \"numValues\": ")
                .append(segment.numValues())
                .append(", \"compression\": \"")
                .append(Codecs.name(segment.metadata().compression().compressionCode()))
                .append("\", \"source\": \"")
                .append(Json.escape(segment.sourceLocation()))
                .append("\"}");
          }
        }
      }
      out.append("]");
    }
  }
}
