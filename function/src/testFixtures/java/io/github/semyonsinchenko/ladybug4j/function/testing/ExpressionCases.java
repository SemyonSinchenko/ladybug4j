package io.github.semyonsinchenko.ladybug4j.function.testing;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/**
 * Reader of {@code fixtures/native-v49/expression/expression-cases.tsv}, the line-oriented
 * rendering of the stage-18 native expression fixtures that {@code
 * tools/generate-expression-fixtures.py} writes and checks. Each record is one tab-separated line
 * whose first field names its kind ({@code row}, {@code compare}, {@code compare-id}, {@code and},
 * {@code not}, {@code is-not-null}, {@code contains}, {@code to-date}, {@code to-date-error},
 * {@code to-date-first-error}, {@code count}, {@code hash}, {@code combine}). Strings are
 * hex-encoded UTF-8, dates are day counts, booleans are {@code true}/{@code false}, and {@code \N}
 * is NULL.
 */
public final class ExpressionCases {

  /** The NULL marker of the cases file. */
  public static final String NULL = "\\N";

  private static final Path FILE =
      Path.of("../fixtures/native-v49/expression/expression-cases.tsv").normalize();

  private static List<String[]> lines;

  private ExpressionCases() {}

  /** The fields after the kind of every record of {@code kind}, in file order. */
  public static synchronized List<String[]> records(String kind) {
    if (lines == null) {
      lines = read();
    }
    List<String[]> out = new ArrayList<>();
    for (String[] line : lines) {
      if (line[0].equals(kind)) {
        String[] fields = new String[line.length - 1];
        System.arraycopy(line, 1, fields, 0, fields.length);
        out.add(fields);
      }
    }
    if (out.isEmpty()) {
      throw new IllegalStateException("no " + kind + " records in " + FILE);
    }
    return out;
  }

  /** Whether a field is the NULL marker. */
  public static boolean isNull(String field) {
    return field.equals(NULL);
  }

  /** A hex-encoded UTF-8 field as bytes, or {@code null}. */
  public static byte[] bytes(String field) {
    return isNull(field) ? null : HexFormat.of().parseHex(field);
  }

  /** A hex-encoded UTF-8 field as a Java string, or {@code null}. */
  public static String text(String field) {
    byte[] bytes = bytes(field);
    return bytes == null ? null : new String(bytes, StandardCharsets.UTF_8);
  }

  /** A {@code true}/{@code false} field, or {@code null}. */
  public static Boolean truth(String field) {
    return isNull(field) ? null : Boolean.valueOf(field);
  }

  /** A signed 64-bit field, or {@code null}. */
  public static Long int64(String field) {
    return isNull(field) ? null : Long.valueOf(field);
  }

  /** A signed 32-bit field, or {@code null}. */
  public static Integer int32(String field) {
    return isNull(field) ? null : Integer.valueOf(field);
  }

  /** A 16-digit unsigned hexadecimal hash field. */
  public static long hash(String field) {
    return Long.parseUnsignedLong(field, 16);
  }

  private static List<String[]> read() {
    try {
      List<String[]> out = new ArrayList<>();
      for (String line : Files.readAllLines(FILE, StandardCharsets.UTF_8)) {
        if (!line.isEmpty() && !line.startsWith("#")) {
          out.add(line.split("\t", -1));
        }
      }
      return out;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
