package io.github.semyonsinchenko.ladybug4j.main.binder;

import io.github.semyonsinchenko.ladybug4j.parser.Parser;
import io.github.semyonsinchenko.ladybug4j.parser.Statement;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Fixture-free helpers of the binder and planner tests in {@code :main}: the repository root, one
 * parsed statement, and a minimal JSON reader. Native catalogs and the binder oracle corpus are in
 * the native-fixture gateway of the {@code testing} package.
 */
public final class BinderFixtures {

  private BinderFixtures() {}

  public static Path repositoryRoot() {
    String root = System.getProperty("ladybug4j.rootDir");
    return root == null ? Path.of("..").toAbsolutePath().normalize() : Path.of(root);
  }

  /** Parses one query into its single statement. */
  public static Statement parse(String query) {
    List<Statement> statements = Parser.parseQuery(query);
    if (statements.size() != 1) {
      throw new AssertionError("expected one statement: " + query);
    }
    return statements.get(0);
  }

  /**
   * A minimal JSON reader (objects, arrays, strings, numbers, booleans, null) for the fixture
   * record; no JSON library is pinned.
   */
  public static final class MiniJson {

    private final String text;
    private int position;

    private MiniJson(String text) {
      this.text = text;
    }

    public static Object parse(Path path) {
      try {
        return parse(Files.readString(path));
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }

    static Object parse(String text) {
      MiniJson reader = new MiniJson(text);
      Object value = reader.value();
      reader.skipWhitespace();
      if (reader.position != reader.text.length()) {
        throw new IllegalArgumentException("trailing JSON content");
      }
      return value;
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
