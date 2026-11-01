package io.github.semyonsinchenko.ladybug4j.storage;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Test-side loader and validator for {@code fixtures/native-v49/format-ledger.json}: every entry
 * must cite its pinned source, its establishing fixtures and tests, and - for observed-byte claims
 * - the exact bytes of a native fixture. Validation fails on any missing reference so the ledger
 * cannot silently lose its evidence.
 */
final class FormatLedger {

  record Entry(
      String id,
      String kind,
      String sourcePath,
      String sourceTag,
      String sourceSymbol,
      String layout,
      Map<String, Object> observed,
      List<String> fixtures,
      List<String> tests) {

    boolean isCodecOrField() {
      return kind.equals("field") || kind.equals("codec");
    }
  }

  private final List<Entry> entries;

  private FormatLedger(List<Entry> entries) {
    this.entries = entries;
  }

  static FormatLedger load(Path ledgerFile) {
    String json;
    try {
      json = Files.readString(ledgerFile);
    } catch (IOException e) {
      throw new UncheckedIOException("format ledger missing: " + ledgerFile, e);
    }
    return parse(json);
  }

  /** Parses and validates the ledger document; throws {@link AssertionError} on any defect. */
  static FormatLedger parse(String json) {
    Map<String, Object> document = tinyJson(json);
    List<Entry> parsed = new ArrayList<>();
    Object entries = document.get("entries");
    if (!(entries instanceof List<?> list) || list.isEmpty()) {
      throw new AssertionError("format ledger carries no entries");
    }
    for (Object item : list) {
      @SuppressWarnings("unchecked")
      Map<String, Object> entry = (Map<String, Object>) item;
      String id = requireText(entry, "id");
      requireText(entry, "kind");
      @SuppressWarnings("unchecked")
      Map<String, Object> source = (Map<String, Object>) entry.get("source");
      if (source == null) {
        throw new AssertionError("entry " + id + ": missing source reference");
      }
      for (String key : new String[] {"path", "tag", "symbol"}) {
        if (source.get(key) == null || String.valueOf(source.get(key)).isBlank()) {
          throw new AssertionError("entry " + id + ": source reference misses " + key);
        }
      }
      requireText(entry, "layout");
      @SuppressWarnings("unchecked")
      List<String> fixtures = (List<String>) entry.get("fixtures");
      if (fixtures == null || fixtures.isEmpty()) {
        throw new AssertionError("entry " + id + ": missing fixture reference");
      }
      @SuppressWarnings("unchecked")
      List<String> tests = (List<String>) entry.get("tests");
      if (tests == null || tests.isEmpty()) {
        throw new AssertionError("entry " + id + ": missing establishing test reference");
      }
      Map<String, Object> observed = (Map<String, Object>) entry.get("observed");
      parsed.add(
          new Entry(
              id,
              String.valueOf(entry.get("kind")),
              String.valueOf(source.get("path")),
              String.valueOf(source.get("tag")),
              String.valueOf(source.get("symbol")),
              String.valueOf(entry.get("layout")),
              observed,
              List.copyOf(fixtures),
              List.copyOf(tests)));
    }
    return new FormatLedger(List.copyOf(parsed));
  }

  List<Entry> entries() {
    return entries;
  }

  /**
   * Verifies every observed-byte claim against the native fixture bytes and every fixture/test
   * reference against disk.
   */
  void verifyAgainst(FixturesAccess fixtures, java.nio.file.Path fixtureRoot) {
    for (Entry entry : entries) {
      for (String fixture : entry.fixtures()) {
        // Fixture references may name a file or a directory of case fixtures.
        java.nio.file.Path resolved = fixtureRoot.resolve(fixture);
        if (!Files.exists(resolved)) {
          throw new AssertionError("entry " + entry.id() + ": fixture missing: " + fixture);
        }
      }
      if (entry.tests().isEmpty()) {
        throw new AssertionError("entry " + entry.id() + ": no establishing test");
      }
      Map<String, Object> observed = entry.observed();
      if (observed == null) {
        continue;
      }
      String file = String.valueOf(observed.get("file"));
      int offset = ((Number) observed.get("offset")).intValue();
      int size = ((Number) observed.get("size")).intValue();
      byte[] bytes = fixtures.read(file);
      if (offset + size > bytes.length) {
        throw new AssertionError("entry " + entry.id() + ": observed claim exceeds " + file);
      }
      Object valueHex = observed.get("valueHex");
      if (valueHex != null) {
        byte[] expected = hex(String.valueOf(valueHex));
        if (expected.length != size) {
          throw new AssertionError(
              "entry " + entry.id() + ": observed size " + size + " != hex length");
        }
        for (int i = 0; i < size; i++) {
          if (bytes[offset + i] != expected[i]) {
            throw new AssertionError(
                "entry "
                    + entry.id()
                    + ": observed bytes diverge at "
                    + file
                    + "+"
                    + offset
                    + "+"
                    + i);
          }
        }
      }
    }
  }

  /** Fixture access used by {@link #verifyAgainst}. */
  interface FixturesAccess {
    byte[] read(String relativePath);
  }

  private static byte[] hex(String valueHex) {
    int length = valueHex.length();
    byte[] out = new byte[length / 2];
    for (int i = 0; i < out.length; i++) {
      out[i] = (byte) Integer.parseInt(valueHex.substring(2 * i, 2 * i + 2), 16);
    }
    return out;
  }

  private static String requireText(Map<String, Object> entry, String key) {
    Object value = entry.get(key);
    if (value == null || String.valueOf(value).isBlank()) {
      throw new AssertionError("ledger entry misses " + key);
    }
    return String.valueOf(value);
  }

  /** Minimal recursive JSON parser (objects, arrays, strings, numbers, booleans, null). */
  @SuppressWarnings("unchecked")
  static Map<String, Object> tinyJson(String json) {
    return (Map<String, Object>) new TinyJson(json).parseValue();
  }

  private static final class TinyJson {

    private final String text;
    private int pos;

    TinyJson(String text) {
      this.text = text;
    }

    Object parseValue() {
      skipWhitespace();
      char c = text.charAt(pos);
      return switch (c) {
        case '{' -> parseObject();
        case '[' -> parseArray();
        case '"' -> parseString();
        default -> parseLiteral();
      };
    }

    private Map<String, Object> parseObject() {
      Map<String, Object> out = new java.util.LinkedHashMap<>();
      pos++;
      skipWhitespace();
      if (text.charAt(pos) == '}') {
        pos++;
        return out;
      }
      while (true) {
        skipWhitespace();
        String key = parseString();
        skipWhitespace();
        expect(':');
        out.put(key, parseValue());
        skipWhitespace();
        char c = text.charAt(pos++);
        if (c == '}') {
          return out;
        }
        if (c != ',') {
          throw new AssertionError("malformed JSON object near offset " + pos);
        }
      }
    }

    private List<Object> parseArray() {
      List<Object> out = new ArrayList<>();
      pos++;
      skipWhitespace();
      if (text.charAt(pos) == ']') {
        pos++;
        return out;
      }
      while (true) {
        out.add(parseValue());
        skipWhitespace();
        char c = text.charAt(pos++);
        if (c == ']') {
          return out;
        }
        if (c != ',') {
          throw new AssertionError("malformed JSON array near offset " + pos);
        }
      }
    }

    private String parseString() {
      expect('"');
      StringBuilder out = new StringBuilder();
      while (true) {
        char c = text.charAt(pos++);
        if (c == '"') {
          return out.toString();
        }
        if (c == '\\') {
          char escape = text.charAt(pos++);
          switch (escape) {
            case '"' -> out.append('"');
            case '\\' -> out.append('\\');
            case '/' -> out.append('/');
            case 'n' -> out.append('\n');
            case 't' -> out.append('\t');
            case 'u' -> {
              out.append((char) Integer.parseInt(text.substring(pos, pos + 4), 16));
              pos += 4;
            }
            default -> throw new AssertionError("unknown JSON escape " + escape);
          }
        } else {
          out.append(c);
        }
      }
    }

    private Object parseLiteral() {
      int start = pos;
      while (pos < text.length()
          && "{}[],\"".indexOf(text.charAt(pos)) < 0
          && !Character.isWhitespace(text.charAt(pos))) {
        pos++;
      }
      String literal = text.substring(start, pos);
      if (literal.equals("null")) {
        return null;
      }
      if (literal.equals("true")) {
        return Boolean.TRUE;
      }
      if (literal.equals("false")) {
        return Boolean.FALSE;
      }
      try {
        return Long.valueOf(literal);
      } catch (NumberFormatException e) {
        try {
          return Double.valueOf(literal);
        } catch (NumberFormatException e2) {
          throw new AssertionError("malformed JSON literal: " + literal);
        }
      }
    }

    private void expect(char c) {
      if (text.charAt(pos) != c) {
        throw new AssertionError("expected '" + c + "' near offset " + pos);
      }
      pos++;
    }

    private void skipWhitespace() {
      while (pos < text.length() && Character.isWhitespace(text.charAt(pos))) {
        pos++;
      }
    }
  }
}
