package io.github.semyonsinchenko.ladybug4j.function;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Test access to {@code fixtures/native-v49/binder/expected.json}, the v0.22.1 liblbug oracle
 * record written by {@code tools/generate-binder-fixtures.py}, for function-level checks.
 */
final class BinderOracleRecords {

  /**
   * One corpus entry with its intent and native outcome; rows hold native value renderings. A
   * {@code beyond-native} entry's rows are native's, which Ladybug4j departs from on purpose.
   */
  record Entry(
      String id,
      String intent,
      String query,
      String outcome,
      String message,
      List<List<String>> rows) {}

  private BinderOracleRecords() {}

  static List<Entry> entries() {
    String root = System.getProperty("ladybug4j.rootDir");
    Path base = root == null ? Path.of("..").toAbsolutePath().normalize() : Path.of(root);
    Map<?, ?> document =
        (Map<?, ?>) MiniJson.parse(base.resolve("fixtures/native-v49/binder/expected.json"));
    List<Entry> entries = new ArrayList<>();
    for (Object item : (List<?>) document.get("entries")) {
      Map<?, ?> entry = (Map<?, ?>) item;
      Map<?, ?> oracle = (Map<?, ?>) entry.get("oracle");
      List<List<String>> rows = null;
      if (oracle.get("rows") != null) {
        rows = new ArrayList<>();
        for (Object row : (List<?>) oracle.get("rows")) {
          List<String> values = new ArrayList<>();
          for (Object value : (List<?>) row) {
            values.add((String) value);
          }
          rows.add(values);
        }
      }
      entries.add(
          new Entry(
              (String) entry.get("id"),
              (String) entry.get("intent"),
              (String) entry.get("query"),
              (String) oracle.get("outcome"),
              (String) oracle.get("message"),
              rows));
    }
    return entries;
  }

  static Entry entry(String id) {
    for (Entry entry : entries()) {
      if (entry.id().equals(id)) {
        return entry;
      }
    }
    throw new AssertionError("no binder corpus entry " + id);
  }

  /**
   * A minimal JSON reader (objects, arrays, strings, numbers, booleans, null) for the fixture
   * record; no JSON library is pinned.
   */
  static final class MiniJson {

    private final String text;
    private int position;

    private MiniJson(String text) {
      this.text = text;
    }

    static Object parse(Path path) {
      try {
        MiniJson reader = new MiniJson(Files.readString(path));
        Object value = reader.value();
        reader.skipWhitespace();
        if (reader.position != reader.text.length()) {
          throw new IllegalArgumentException("trailing JSON content in " + path);
        }
        return value;
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }

    private Object value() {
      skipWhitespace();
      char c = text.charAt(position);
      return switch (c) {
        case '{' -> object();
        case '[' -> array();
        case '"' -> string();
        case 't' -> literal("true", Boolean.TRUE);
        case 'f' -> literal("false", Boolean.FALSE);
        case 'n' -> literal("null", null);
        default -> number();
      };
    }

    private Map<String, Object> object() {
      Map<String, Object> result = new LinkedHashMap<>();
      position++;
      skipWhitespace();
      if (text.charAt(position) == '}') {
        position++;
        return result;
      }
      while (true) {
        skipWhitespace();
        String key = string();
        skipWhitespace();
        expect(':');
        result.put(key, value());
        skipWhitespace();
        if (text.charAt(position++) == '}') {
          return result;
        }
      }
    }

    private List<Object> array() {
      List<Object> result = new ArrayList<>();
      position++;
      skipWhitespace();
      if (text.charAt(position) == ']') {
        position++;
        return result;
      }
      while (true) {
        result.add(value());
        skipWhitespace();
        if (text.charAt(position++) == ']') {
          return result;
        }
      }
    }

    private String string() {
      expect('"');
      StringBuilder result = new StringBuilder();
      while (true) {
        char c = text.charAt(position++);
        if (c == '"') {
          return result.toString();
        }
        if (c != '\\') {
          result.append(c);
          continue;
        }
        char escape = text.charAt(position++);
        switch (escape) {
          case '"', '\\', '/' -> result.append(escape);
          case 'b' -> result.append('\b');
          case 'f' -> result.append('\f');
          case 'n' -> result.append('\n');
          case 'r' -> result.append('\r');
          case 't' -> result.append('\t');
          case 'u' -> {
            result.append((char) Integer.parseInt(text.substring(position, position + 4), 16));
            position += 4;
          }
          default -> throw new IllegalArgumentException("bad JSON escape \\" + escape);
        }
      }
    }

    private Number number() {
      int start = position;
      while (position < text.length() && "+-0123456789.eE".indexOf(text.charAt(position)) >= 0) {
        position++;
      }
      String digits = text.substring(start, position);
      if (digits.contains(".") || digits.contains("e") || digits.contains("E")) {
        return Double.parseDouble(digits);
      }
      // UINT64 parameter values exceed the long range.
      java.math.BigInteger value = new java.math.BigInteger(digits);
      return value.bitLength() < 64 ? (Number) value.longValue() : value;
    }

    private Object literal(String word, Object value) {
      if (!text.startsWith(word, position)) {
        throw new IllegalArgumentException("bad JSON literal at " + position);
      }
      position += word.length();
      return value;
    }

    private void expect(char c) {
      if (text.charAt(position++) != c) {
        throw new IllegalArgumentException("expected '" + c + "' at " + (position - 1));
      }
    }

    private void skipWhitespace() {
      while (position < text.length() && Character.isWhitespace(text.charAt(position))) {
        position++;
      }
    }
  }
}
