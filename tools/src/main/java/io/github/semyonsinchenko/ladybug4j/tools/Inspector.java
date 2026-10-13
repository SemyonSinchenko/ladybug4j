package io.github.semyonsinchenko.ladybug4j.tools;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.UnsupportedFormatException;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedPlatformException;
import io.github.semyonsinchenko.ladybug4j.storage.FormatInspector;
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
            .append(", \"decoded\": false}");
        out.append(i == ranges.size() - 1 ? "\n" : ",\n");
      }
      out.append("  ]\n");
      out.append("}\n");
      return out.toString();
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
              .append(" (undecoded, outside F0 scope)\n");
        }
      }
      return out.toString();
    }
  }
}
