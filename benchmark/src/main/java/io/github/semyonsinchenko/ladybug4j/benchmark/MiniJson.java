package io.github.semyonsinchenko.ladybug4j.benchmark;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A minimal JSON reader (objects, arrays, strings, numbers, booleans, null) for the dataset
 * manifest; no JSON library is pinned. Objects keep their key order; integers parse to {@link
 * Long}.
 */
final class MiniJson {

  private final String text;
  private int position;

  private MiniJson(String text) {
    this.text = text;
  }

  /**
   * Parses one JSON document.
   *
   * @throws IllegalArgumentException on malformed or trailing content
   */
  static Object parse(String text) {
    MiniJson reader = new MiniJson(text);
    try {
      Object value = reader.value();
      reader.skipWhitespace();
      if (reader.position != reader.text.length()) {
        throw new IllegalArgumentException("trailing JSON content at " + reader.position);
      }
      return value;
    } catch (IndexOutOfBoundsException truncated) {
      throw new IllegalArgumentException("truncated JSON", truncated);
    }
  }

  private Object value() {
    skipWhitespace();
    return switch (text.charAt(position)) {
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
      char next = text.charAt(position++);
      if (next == '}') {
        return result;
      }
      if (next != ',') {
        throw new IllegalArgumentException("expected ',' or '}' at " + (position - 1));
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
      char next = text.charAt(position++);
      if (next == ']') {
        return result;
      }
      if (next != ',') {
        throw new IllegalArgumentException("expected ',' or ']' at " + (position - 1));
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
    if (digits.isEmpty()) {
      throw new IllegalArgumentException("unexpected JSON content at " + start);
    }
    if (digits.contains(".") || digits.contains("e") || digits.contains("E")) {
      return Double.parseDouble(digits);
    }
    return Long.parseLong(digits);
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
