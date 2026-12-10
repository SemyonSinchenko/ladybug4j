package io.github.semyonsinchenko.ladybug4j.function.string;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Native {@code v0.22.1}'s utf8proc 2.4.0 tables (Unicode 12.1.0): case mappings and grapheme
 * boundary classes, read once from {@code utf8proc-tables.txt}, which {@code
 * tools/generate-utf8proc-tables.py} generates from the pinned {@code third_party/utf8proc}. The
 * JVM's {@link Character} tables are a later Unicode version and differ in about seventy mappings,
 * so the string functions read these instead.
 *
 * <p>Lifetime: immutable tables of the class; lookups are allocation-free binary searches.
 */
public final class Utf8procTables {

  /** utf8proc's {@code UTF8PROC_BOUNDCLASS_*} values the grapheme rules use. */
  static final int START = 0;

  static final int OTHER = 1;
  static final int CR = 2;
  static final int LF = 3;
  static final int CONTROL = 4;
  static final int EXTEND = 5;
  static final int L = 6;
  static final int V = 7;
  static final int T = 8;
  static final int LV = 9;
  static final int LVT = 10;
  static final int REGIONAL_INDICATOR = 11;
  static final int SPACINGMARK = 12;
  static final int PREPEND = 13;
  static final int ZWJ = 14;
  static final int EXTENDED_PICTOGRAPHIC = 19;
  static final int E_ZWG = 20;

  private static final String RESOURCE = "utf8proc-tables.txt";

  /** The table's Unicode version, {@code 12.1.0} at the pinned tag. */
  public static final String UNICODE_VERSION;

  private static final int[] BOUND_STARTS;
  private static final byte[] BOUND_CLASSES;
  private static final int[] LOWER_KEYS;
  private static final int[] LOWER_VALUES;
  private static final int[] UPPER_KEYS;
  private static final int[] UPPER_VALUES;

  static {
    int[][] columns = new int[6][];
    int[] sizes = new int[6];
    for (int i = 0; i < columns.length; i++) {
      columns[i] = new int[2048];
    }
    String version = null;
    try (InputStream stream = Utf8procTables.class.getResourceAsStream(RESOURCE)) {
      if (stream == null) {
        throw new IllegalStateException("missing resource " + RESOURCE);
      }
      BufferedReader reader =
          new BufferedReader(new InputStreamReader(stream, StandardCharsets.US_ASCII));
      for (String line = reader.readLine(); line != null; line = reader.readLine()) {
        if (line.isEmpty() || line.charAt(0) == '#') {
          continue;
        }
        String[] fields = line.split(" ");
        switch (fields[0]) {
          case "V" -> version = fields[1];
          case "B" -> {
            append(columns, sizes, 0, Integer.parseInt(fields[1], 16));
            append(columns, sizes, 1, Integer.parseInt(fields[2]));
          }
          case "L" -> {
            append(columns, sizes, 2, Integer.parseInt(fields[1], 16));
            append(columns, sizes, 3, Integer.parseInt(fields[2], 16));
          }
          case "U" -> {
            append(columns, sizes, 4, Integer.parseInt(fields[1], 16));
            append(columns, sizes, 5, Integer.parseInt(fields[2], 16));
          }
          default -> throw new IllegalStateException("bad line in " + RESOURCE + ": " + line);
        }
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    UNICODE_VERSION = version;
    BOUND_STARTS = Arrays.copyOf(columns[0], sizes[0]);
    BOUND_CLASSES = new byte[sizes[1]];
    for (int i = 0; i < sizes[1]; i++) {
      BOUND_CLASSES[i] = (byte) columns[1][i];
    }
    LOWER_KEYS = Arrays.copyOf(columns[2], sizes[2]);
    LOWER_VALUES = Arrays.copyOf(columns[3], sizes[3]);
    UPPER_KEYS = Arrays.copyOf(columns[4], sizes[4]);
    UPPER_VALUES = Arrays.copyOf(columns[5], sizes[5]);
  }

  private Utf8procTables() {}

  private static void append(int[][] columns, int[] sizes, int column, int value) {
    if (sizes[column] == columns[column].length) {
      columns[column] = Arrays.copyOf(columns[column], sizes[column] * 2);
    }
    columns[column][sizes[column]++] = value;
  }

  /** Native {@code utf8proc_tolower}: the simple lower-case mapping, or the code point itself. */
  public static int lower(int codePoint) {
    int at = Arrays.binarySearch(LOWER_KEYS, codePoint);
    return at >= 0 ? LOWER_VALUES[at] : codePoint;
  }

  /** Native {@code utf8proc_toupper}: the simple upper-case mapping, or the code point itself. */
  public static int upper(int codePoint) {
    int at = Arrays.binarySearch(UPPER_KEYS, codePoint);
    return at >= 0 ? UPPER_VALUES[at] : codePoint;
  }

  /** The grapheme boundary class of a code point in {@code [0, 0x10FFFF]}. */
  static int boundClass(int codePoint) {
    int at = Arrays.binarySearch(BOUND_STARTS, codePoint);
    return BOUND_CLASSES[at >= 0 ? at : -at - 2];
  }

  /**
   * Native {@code grapheme_break_simple}: whether a grapheme boundary lies between classes {@code
   * last} and {@code next} (TR29 rules GB1 to GB999 as utf8proc 2.4.0 encodes them).
   */
  private static boolean breakSimple(int last, int next) {
    if (last == START) return true;
    if (last == CR && next == LF) return false;
    if (last >= CR && last <= CONTROL) return true;
    if (next >= CR && next <= CONTROL) return true;
    if (last == L && (next == L || next == V || next == LV || next == LVT)) return false;
    if ((last == LV || last == V) && (next == V || next == T)) return false;
    if ((last == LVT || last == T) && next == T) return false;
    if (next == EXTEND || next == ZWJ || next == SPACINGMARK || last == PREPEND) return false;
    if (last == E_ZWG && next == EXTENDED_PICTOGRAPHIC) return false;
    return !(last == REGIONAL_INDICATOR && next == REGIONAL_INDICATOR);
  }

  /**
   * Native {@code grapheme_break_extended} with its state: whether a boundary lies before a code
   * point of class {@code next}, given the state from the previous call ({@link #START} first).
   * Returns the boundary in bit 32 and the next state in the low bits, so the caller keeps one
   * primitive.
   */
  static long breakExtended(int state, int next) {
    boolean permitted = breakSimple(state, next);
    int nextState;
    if (state == next && next == REGIONAL_INDICATOR) {
      // GB12/13: after two regional indicators, force a break.
      nextState = OTHER;
    } else if (state == EXTENDED_PICTOGRAPHIC) {
      // GB11: fold extends into the pictograph and record a following ZWJ.
      nextState = next == EXTEND ? EXTENDED_PICTOGRAPHIC : next == ZWJ ? E_ZWG : next;
    } else {
      nextState = next;
    }
    return (permitted ? 1L << 32 : 0L) | nextState;
  }
}
