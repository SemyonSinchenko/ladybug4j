package io.github.semyonsinchenko.ladybug4j.storage.wal;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Test-side loader for the WAL fixture corpus documents ({@code wal-manifest.json} and {@code
 * wal-ledger.json}): locates the corpus, reads files, and parses the small deterministic JSON
 * documents without adding a parser dependency to the build.
 */
final class WalFixtures {

  static final java.nio.file.Path ROOT = locateRepoRoot().resolve("fixtures/native-v49/wal");

  private WalFixtures() {}

  static java.nio.file.Path path(String relativePath) {
    return ROOT.resolve(relativePath);
  }

  static byte[] bytes(String relativePath) {
    try {
      return java.nio.file.Files.readAllBytes(path(relativePath));
    } catch (java.io.IOException e) {
      throw new java.io.UncheckedIOException("fixture missing: " + relativePath, e);
    }
  }

  @SuppressWarnings("unchecked")
  static Map<String, Object> json(String relativePath) {
    try {
      return jsonText(java.nio.file.Files.readString(path(relativePath)));
    } catch (java.io.IOException e) {
      throw new java.io.UncheckedIOException("cannot read " + relativePath, e);
    }
  }

  @SuppressWarnings("unchecked")
  static Map<String, Object> jsonText(String json) {
    return (Map<String, Object>) new TinyJson(json).parseValue();
  }

  private static java.nio.file.Path locateRepoRoot() {
    java.nio.file.Path cwd = java.nio.file.Paths.get("").toAbsolutePath();
    for (java.nio.file.Path dir = cwd; dir != null; dir = dir.getParent()) {
      if (java.nio.file.Files.exists(dir.resolve("settings.gradle.kts"))) {
        return dir;
      }
    }
    throw new IllegalStateException("cannot locate the repository root from " + cwd);
  }

  /** Minimal recursive-descent JSON parser for the corpus documents. */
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
      Map<String, Object> out = new LinkedHashMap<>();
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
