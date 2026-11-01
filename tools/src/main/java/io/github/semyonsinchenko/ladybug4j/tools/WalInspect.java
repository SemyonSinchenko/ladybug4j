package io.github.semyonsinchenko.ladybug4j.tools;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.CapabilityLevel;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedPlatformException;
import io.github.semyonsinchenko.ladybug4j.storage.wal.SerializedValueVector;
import io.github.semyonsinchenko.ladybug4j.storage.wal.WalInspector;
import io.github.semyonsinchenko.ladybug4j.storage.wal.WalRecord;
import io.github.semyonsinchenko.ladybug4j.storage.wal.WalRecordType;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The explicit read-only WAL inspection command: validates one selected active or frozen WAL
 * artifact and renders a stable report. It never follows the database identity, never opens the
 * database for query execution, and never mutates an artifact; a W0 report makes no replay or
 * recovery claim and names the prerequisite F0 scope separately.
 *
 * <p>Usage: {@code wal inspect <wal-artifact> [--json]}. Exit codes: 0 a report was produced (any
 * tail classification - the report content carries it), 1 inspection failure, 2 usage error. JSON
 * uses a fixed field order so repeated inspection of one file by the same implementation is
 * byte-identical; failures render the same deterministic documents to stderr.
 *
 * <p>Lifetime: one inspection session ({@code EXECUTION_GLOBAL}).
 */
public final class WalInspect {

  private WalInspect() {}

  /** JVM entry point. */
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
        return usage(err, json, "exactly one WAL artifact is expected");
      }
    }
    if (file == null) {
      return usage(err, json, "wal inspect <wal-artifact> [--json]");
    }
    try {
      WalInspector.Report report = WalInspector.inspect(Path.of(file));
      out.print(json ? Json.render(report) : Human.render(report));
      return 0;
    } catch (UnsupportedPlatformException failure) {
      renderFailure(err, json, "unsupported-platform", failure.getMessage());
      return 1;
    } catch (FormatException failure) {
      renderFailure(err, json, "invalid-format", failure.getMessage());
      return 1;
    }
  }

  private static int usage(PrintStream err, boolean json, String message) {
    renderFailure(err, json, "usage", message);
    return 2;
  }

  private static void renderFailure(PrintStream err, boolean json, String kind, String message) {
    Map<String, Object> error = new LinkedHashMap<>();
    error.put("kind", kind);
    error.put("message", message);
    Map<String, Object> document = new LinkedHashMap<>();
    document.put("error", error);
    err.print(json ? JsonObject.emit(document) : "wal inspect: " + kind + ": " + message + "\n");
  }

  /** Deterministic JSON rendering of one WAL inspection report. */
  static final class Json {

    private Json() {}

    static String render(WalInspector.Report report) {
      Map<String, Object> document = new LinkedHashMap<>();
      document.put("compatibilityLevel", WalInspector.COMPATIBILITY_LEVEL);
      document.put("prerequisiteLevel", WalInspector.PREREQUISITE_LEVEL);
      document.put("nativeTag", NativeFormat.NATIVE_TAG);
      document.put("fileSizeBytes", report.fileSizeBytes());
      document.put("databaseId", report.hasHeader() ? report.header().databaseIdString() : null);
      document.put(
          "checksumsEnabled", report.hasHeader() ? report.header().checksumsEnabled() : null);
      List<Object> records = new ArrayList<>();
      for (WalInspector.Entry entry : report.records()) {
        records.add(recordJson(entry));
      }
      document.put("records", records);
      document.put("lastCommitEndOffset", report.lastCommitEndOffset());
      document.put("replayBoundaryOffset", report.replayBoundaryOffset());
      document.put("checkpoint", report.checkpoint().name());
      document.put("checkpointOffsets", List.copyOf(report.checkpointOffsets()));
      document.put(
          "lastCheckpointEndOffset",
          report.lastCheckpointEndOffset() < 0 ? null : report.lastCheckpointEndOffset());
      document.put("suffix", report.suffix().name());
      document.put(
          "firstAffectedOffset",
          report.firstAffectedOffset() < 0 ? null : report.firstAffectedOffset());
      document.put("availableExtent", report.availableExtent());
      document.put(
          "replay",
          "unsupported: "
              + CapabilityLevel.W0.publishedName()
              + " inspection does not replay or recover");
      document.put(
          "shadow",
          "unsupported: "
              + CapabilityLevel.W0.publishedName()
              + " inspection does not parse or apply shadows");
      document.put("diagnostics", List.copyOf(report.diagnostics()));
      return JsonObject.emit(document);
    }

    private static Map<String, Object> recordJson(WalInspector.Entry entry) {
      var frame = entry.frame();
      Map<String, Object> json = new LinkedHashMap<>();
      json.put("startOffset", frame.startOffset());
      json.put("endOffset", frame.endOffset());
      json.put("framedLength", frame.framedLength());
      json.put("payloadStart", frame.payloadStart());
      json.put("payloadEnd", frame.payloadEnd());
      json.put("type", frame.type().map(WalRecordType::name).orElse("UNKNOWN_RECORD"));
      json.put("typeCode", frame.typeCode());
      json.put("checksummed", frame.checksummed());
      json.put("payloadSupport", entry.support().name());
      if (entry.record() != null) {
        Map<String, Object> fields = new LinkedHashMap<>();
        entry.record().accept(new RecordFieldCollector(fields));
        json.put("record", fields);
      }
      if (entry.trailer() != null) {
        Map<String, Object> trailer = new LinkedHashMap<>();
        trailer.put("bodyEnd", entry.trailer().bodyEnd());
        trailer.put("present", entry.trailer().present());
        trailer.put("ownerCatalogName", entry.trailer().ownerCatalogName());
        json.put("ownerCatalogTrailer", trailer);
      }
      if (entry.diagnostic() != null) {
        json.put("diagnostic", entry.diagnostic());
      }
      return json;
    }
  }

  /** Minimal deterministic JSON emitter for ordered maps, lists, scalars, and nulls. */
  static final class JsonObject {

    private JsonObject() {}

    static String emit(Object value) {
      StringBuilder out = new StringBuilder();
      emitValue(out, value);
      return out.toString();
    }

    private static void emitValue(StringBuilder out, Object value) {
      switch (value) {
        case null -> out.append("null");
        case String string -> emitString(out, string);
        case Map<?, ?> map -> emitMap(out, map);
        case List<?> list -> emitList(out, list);
        case Boolean bool -> out.append(bool);
        case Float number -> emitString(out, number.toString());
        case Double number -> emitString(out, number.toString());
        case Number number -> out.append(number);
        default -> emitString(out, value.toString());
      }
    }

    private static void emitMap(StringBuilder out, Map<?, ?> map) {
      out.append("{");
      boolean first = true;
      for (Map.Entry<?, ?> entry : map.entrySet()) {
        if (!first) {
          out.append(", ");
        }
        first = false;
        emitString(out, String.valueOf(entry.getKey()));
        out.append(": ");
        emitValue(out, entry.getValue());
      }
      out.append("}");
    }

    private static void emitList(StringBuilder out, List<?> list) {
      out.append("[");
      for (int i = 0; i < list.size(); i++) {
        if (i > 0) {
          out.append(", ");
        }
        emitValue(out, list.get(i));
      }
      out.append("]");
    }

    private static void emitString(StringBuilder out, String value) {
      out.append('"').append(Inspector.Json.escape(value)).append('"');
    }
  }

  /** Collects the per-variant record fields through the one exhaustive visitor. */
  private static final class RecordFieldCollector implements WalRecord.Visitor<Void> {

    private final Map<String, Object> fields;

    RecordFieldCollector(Map<String, Object> fields) {
      this.fields = fields;
    }

    private void opaqueBody(WalRecord record, long bodyStart, long bodyEnd) {
      fields.put("opaque", true);
      fields.put("bodyStart", bodyStart);
      fields.put("bodyEnd", bodyEnd);
    }

    @Override
    public Void visitBeginTransaction(WalRecord.BeginTransaction record) {
      fields.put("kind", record.type().name());
      return null;
    }

    @Override
    public Void visitCommit(WalRecord.Commit record) {
      fields.put("kind", record.type().name());
      return null;
    }

    @Override
    public Void visitCheckpoint(WalRecord.Checkpoint record) {
      fields.put("kind", record.type().name());
      fields.put("bundleFormatVersion", record.bundleFormatVersion());
      return null;
    }

    @Override
    public Void visitCopyTable(WalRecord.CopyTable record) {
      fields.put("kind", record.type().name());
      fields.put("tableId", record.tableId());
      return null;
    }

    @Override
    public Void visitCreateCatalogEntry(WalRecord.CreateCatalogEntry record) {
      fields.put("kind", record.type().name());
      opaqueBody(record, record.bodyStart(), record.bodyEnd());
      return null;
    }

    @Override
    public Void visitCreateIndex(WalRecord.CreateIndex record) {
      fields.put("kind", record.type().name());
      opaqueBody(record, record.bodyStart(), record.bodyEnd());
      return null;
    }

    @Override
    public Void visitDropCatalogEntry(WalRecord.DropCatalogEntry record) {
      fields.put("kind", record.type().name());
      fields.put("entryId", record.entryId());
      fields.put("entryTypeCode", record.entryTypeCode());
      return null;
    }

    @Override
    public Void visitAlterTableEntry(WalRecord.AlterTableEntry record) {
      fields.put("kind", record.type().name());
      opaqueBody(record, record.bodyStart(), record.bodyEnd());
      return null;
    }

    @Override
    public Void visitUpdateSequence(WalRecord.UpdateSequence record) {
      fields.put("kind", record.type().name());
      fields.put("sequenceId", record.sequenceId());
      fields.put("kCount", record.kCount());
      return null;
    }

    @Override
    public Void visitUpdateSequenceNamed(WalRecord.UpdateSequenceNamed record) {
      fields.put("kind", record.type().name());
      fields.put("sequenceId", record.sequenceId());
      fields.put("kCount", record.kCount());
      fields.put("sequenceName", record.sequenceName());
      return null;
    }

    @Override
    public Void visitTableInsertion(WalRecord.TableInsertion record) {
      fields.put("kind", record.type().name());
      fields.put("tableId", record.tableId());
      fields.put("tableTypeCode", record.tableTypeCode());
      fields.put("numRows", record.numRows());
      List<Object> vectors = new ArrayList<>();
      for (SerializedValueVector vector : record.vectors()) {
        vectors.add(vectorJson(vector));
      }
      fields.put("vectors", vectors);
      return null;
    }

    private Map<String, Object> vectorJson(SerializedValueVector vector) {
      Map<String, Object> json = new LinkedHashMap<>();
      json.put("logicalType", vector.logicalType().toString());
      if (vector.decoded()) {
        json.put("numValues", vector.numValues());
        json.put("allValid", vector.allValid());
        List<Object> values = new ArrayList<>();
        for (SerializedValueVector.SerializedValue value : vector.values()) {
          Map<String, Object> valueJson = new LinkedHashMap<>();
          valueJson.put("isNull", value.isNull());
          valueJson.put("value", value.isNull() ? null : value.value());
          values.add(valueJson);
        }
        json.put("values", values);
      } else {
        json.put("numValues", vector.numValues());
        json.put("allValid", vector.allValid());
        Map<String, Object> opaque = new LinkedHashMap<>();
        opaque.put("valueRegionStart", vector.valueRegionStart());
        opaque.put("valueRegionEnd", vector.valueRegionEnd());
        json.put("opaque", opaque);
      }
      return json;
    }

    @Override
    public Void visitNodeDeletion(WalRecord.NodeDeletion record) {
      fields.put("kind", record.type().name());
      fields.put("tableId", record.tableId());
      fields.put("nodeOffset", record.nodeOffset());
      fields.put("pkVector", vectorJson(record.pkVector()));
      return null;
    }

    @Override
    public Void visitNodeUpdate(WalRecord.NodeUpdate record) {
      fields.put("kind", record.type().name());
      fields.put("tableId", record.tableId());
      fields.put("columnId", record.columnId());
      fields.put("nodeOffset", record.nodeOffset());
      fields.put("propertyVector", vectorJson(record.propertyVector()));
      return null;
    }

    @Override
    public Void visitRelDeletion(WalRecord.RelDeletion record) {
      fields.put("kind", record.type().name());
      fields.put("tableId", record.tableId());
      fields.put("srcNodeVector", vectorJson(record.srcNodeVector()));
      fields.put("dstNodeVector", vectorJson(record.dstNodeVector()));
      fields.put("relIdVector", vectorJson(record.relIdVector()));
      return null;
    }

    @Override
    public Void visitRelDetachDelete(WalRecord.RelDetachDelete record) {
      fields.put("kind", record.type().name());
      fields.put("tableId", record.tableId());
      fields.put("directionCode", record.directionCode());
      fields.put("srcNodeVector", vectorJson(record.srcNodeVector()));
      return null;
    }

    @Override
    public Void visitRelUpdate(WalRecord.RelUpdate record) {
      fields.put("kind", record.type().name());
      fields.put("tableId", record.tableId());
      fields.put("columnId", record.columnId());
      fields.put("srcNodeVector", vectorJson(record.srcNodeVector()));
      fields.put("dstNodeVector", vectorJson(record.dstNodeVector()));
      fields.put("relIdVector", vectorJson(record.relIdVector()));
      fields.put("propertyVector", vectorJson(record.propertyVector()));
      return null;
    }

    @Override
    public Void visitLoadExtension(WalRecord.LoadExtension record) {
      fields.put("kind", record.type().name());
      fields.put("path", record.path());
      return null;
    }
  }

  /** Human-readable rendering of one WAL inspection report. */
  static final class Human {

    private Human() {}

    static String render(WalInspector.Report report) {
      StringBuilder out = new StringBuilder();
      out.append("ladybug4j WAL inspection\n");
      out.append("  compatibility:      ")
          .append(WalInspector.COMPATIBILITY_LEVEL)
          .append(" (native tag ")
          .append(NativeFormat.NATIVE_TAG)
          .append(", prerequisite ")
          .append(WalInspector.PREREQUISITE_LEVEL)
          .append(")\n");
      if (report.hasHeader()) {
        out.append("  database id:        ")
            .append(report.header().databaseIdString())
            .append("\n");
        out.append("  checksums:          ")
            .append(report.header().checksumsEnabled() ? "enabled" : "disabled")
            .append("\n");
      } else {
        out.append("  header:             none (empty WAL)\n");
      }
      out.append("  file size:          ").append(report.fileSizeBytes()).append(" bytes\n");
      out.append("  records:            ").append(report.records().size()).append("\n");
      for (WalInspector.Entry entry : report.records()) {
        renderRecordLine(out, entry);
      }
      out.append("  last commit end:    ").append(report.lastCommitEndOffset()).append("\n");
      out.append("  replay boundary:    ").append(report.replayBoundaryOffset()).append("\n");
      out.append("  checkpoint:         ").append(report.checkpoint());
      if (!report.checkpointOffsets().isEmpty()) {
        out.append(" at offset");
        out.append(report.checkpointOffsets().size() == 1 ? " " : "s ");
        for (int i = 0; i < report.checkpointOffsets().size(); i++) {
          out.append(i == 0 ? "" : ", ").append(report.checkpointOffsets().get(i));
        }
      }
      out.append("\n");
      out.append("  tail:               ").append(report.suffix());
      if (report.firstAffectedOffset() >= 0) {
        out.append(" at offset ")
            .append(report.firstAffectedOffset())
            .append(" (")
            .append(report.availableExtent())
            .append(" bytes available)");
      }
      out.append("\n");
      for (String diagnostic : report.diagnostics()) {
        out.append("  diagnostic:         ").append(diagnostic).append("\n");
      }
      out.append(
          "  replay/recovery:    unsupported; "
              + CapabilityLevel.W0.publishedName()
              + " inspection does not replay\n");
      return out.toString();
    }

    private static void renderRecordLine(StringBuilder out, WalInspector.Entry entry) {
      var frame = entry.frame();
      out.append("    @")
          .append(frame.startOffset())
          .append(" len ")
          .append(frame.framedLength())
          .append(" ")
          .append(frame.type().map(WalRecordType::name).orElse("UNKNOWN_RECORD"))
          .append("[")
          .append(frame.typeCode())
          .append("]")
          .append(" ")
          .append(entry.support());
      WalRecord record = entry.record();
      switch (record) {
        case null -> {}
        case WalRecord.TableInsertion insertion ->
            out.append(" table ")
                .append(insertion.tableId())
                .append(" rows ")
                .append(insertion.numRows());
        case WalRecord.CopyTable copy -> out.append(" table ").append(copy.tableId());
        case WalRecord.NodeUpdate update ->
            out.append(" table ")
                .append(update.tableId())
                .append(" column ")
                .append(update.columnId())
                .append(" offset ")
                .append(update.nodeOffset());
        case WalRecord.LoadExtension extension -> out.append(" path ").append(extension.path());
        case WalRecord.UpdateSequenceNamed sequence ->
            out.append(" sequence ").append(sequence.sequenceName());
        case WalRecord.Checkpoint checkpoint ->
            out.append(" bundle version ").append(checkpoint.bundleFormatVersion());
        case WalRecord.BeginTransaction _,
            WalRecord.Commit _,
            WalRecord.CreateCatalogEntry _,
            WalRecord.CreateIndex _,
            WalRecord.DropCatalogEntry _,
            WalRecord.AlterTableEntry _,
            WalRecord.UpdateSequence _,
            WalRecord.NodeDeletion _,
            WalRecord.RelDeletion _,
            WalRecord.RelDetachDelete _,
            WalRecord.RelUpdate _ -> {}
      }
      if (entry.trailer() != null && !entry.trailer().isMainCatalog()) {
        out.append(" catalog ").append(entry.trailer().ownerCatalogName());
      }
      out.append("\n");
    }
  }
}
