package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.catalog.Catalog;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatReader;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Opens the committed node-scan fixture databases through the production read path and parses the
 * oracle captures, so differential tests compare Java scans against captured native output.
 */
final class NodeScanFixtures {

  /** One parsed oracle capture: the header columns plus string rows ({@code ""} marks null). */
  record Capture(List<String> columns, List<String[]> rows) {}

  private NodeScanFixtures() {}

  static Path root() {
    return Fixtures.ROOT.resolve("node-scan");
  }

  static Path db(String name) {
    return root().resolve(name).resolve(name);
  }

  /** The sha-256 of one file, hex-encoded. */
  static String sha256(Path path) {
    try {
      byte[] bytes = Files.readAllBytes(path);
      StringBuilder out = new StringBuilder();
      for (byte b : bytes) {
        out.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
      }
      return out.toString();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** The node-scan manifest parsed as generic values (maps, lists, strings, numbers, booleans). */
  static Object manifest() {
    return MiniJson.parse(root().resolve("node-scan-manifest.json"));
  }

  /**
   * Opens the named node table of one fixture database through the production read path: W0
   * pending-artifact gate, header decode, catalog and storage-metadata decode, and full geometry
   * validation. The caller closes the file.
   */
  static Opened open(String databaseName, String tableName) {
    return openPath(db(databaseName), tableName);
  }

  /** {@link #open(String, String)} over an explicit path, such as a temporary fixture copy. */
  static Opened openPath(Path path, String tableName) {
    return openPath(path, tableName, null);
  }

  /**
   * {@link #open(String, String)} with the page cache under {@code memory}, or under a generous
   * test budget when {@code memory} is {@code null}.
   */
  static Opened open(String databaseName, String tableName, MemoryManager memory) {
    return openPath(db(databaseName), tableName, memory);
  }

  private static Opened openPath(Path path, String tableName, MemoryManager memory) {
    String databaseName = path.getFileName().toString();
    PageFile file = PageFile.open(path);
    BufferManager cache = null;
    try {
      byte[] pageZero;
      try (PageFile.Lease lease = file.leaseHeaderPage()) {
        pageZero = lease.readPage(0);
      }
      DatabaseHeader header =
          DatabaseHeader.decode(FormatReader.over(pageZero, 0, DatabaseHeader.NATIVE_BYTE_WIDTH));
      Catalog catalog = CatalogReader.read(file, header);
      StorageMetadata metadata = StorageMetadataReader.read(file, header, catalog);
      CatalogEntry entry = catalog.tableByName(tableName);
      if (entry == null) {
        throw new FormatException(
            "fixture database " + databaseName + " has no table " + tableName);
      }
      StorageMetadata.NodeTableStorage storage = null;
      for (StorageMetadata.NodeTableStorage candidate : metadata.nodeTables()) {
        if (candidate.tableId() == entry.oid().value()) {
          storage = candidate;
          break;
        }
      }
      if (storage == null) {
        throw new FormatException(
            "fixture database " + databaseName + " has no storage section for " + tableName);
      }
      cache = memory == null ? TestPageCaches.open(file) : TestPageCaches.open(file, memory);
      return new Opened(path, file, cache, storage, NodeTable.open(entry, storage, cache));
    } catch (RuntimeException failure) {
      if (cache != null) {
        cache.close();
      }
      file.close();
      throw failure;
    }
  }

  /** One opened fixture table plus the decoded storage metadata it was opened from. */
  record Opened(
      Path path,
      PageFile file,
      BufferManager cache,
      StorageMetadata.NodeTableStorage storage,
      NodeTable table)
      implements AutoCloseable {

    @Override
    public void close() {
      try {
        cache.close();
      } finally {
        file.close();
      }
    }
  }

  /** Parses one normalized oracle capture ({@code mode} marker, CSV header, CSV rows). */
  static Capture capture(String relativePath) {
    try {
      List<String> lines = Files.readAllLines(root().resolve(relativePath));
      if (lines.isEmpty() || !lines.get(0).startsWith("mode set as")) {
        throw new FormatException("capture " + relativePath + " lacks the output-mode marker");
      }
      List<String> columns = List.of(lines.get(1).split(",", -1));
      List<String[]> rows = new ArrayList<>(lines.size() - 2);
      for (int i = 2; i < lines.size(); i++) {
        String line = lines.get(i);
        // The capture trailer (tuple/column counts and the timing line) follows the rows.
        if (line.isEmpty() || line.startsWith("(") || line.startsWith("Time:")) {
          break;
        }
        rows.add(splitCsv(line, columns.size()));
      }
      return new Capture(columns, rows);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Splits one capture CSV line; a quoted-empty field is the native NULL rendering. */
  static String[] splitCsv(String line, int columns) {
    String[] out = new String[columns];
    int field = 0;
    int start = 0;
    for (int i = 0; i < line.length(); i++) {
      if (line.charAt(i) == ',') {
        out[field++] = csvField(line.substring(start, i));
        start = i + 1;
      }
    }
    out[field] = csvField(line.substring(start));
    return out;
  }

  private static String csvField(String raw) {
    if (raw.length() >= 2 && raw.charAt(0) == '"' && raw.charAt(raw.length() - 1) == '"') {
      String inner = raw.substring(1, raw.length() - 1);
      return inner.isEmpty() ? null : inner;
    }
    return raw;
  }

  /**
   * A minimal JSON reader for the fixture manifest: objects, arrays, strings, numbers, booleans,
   * and null into plain Java values. No JSON library is pinned, so tests parse the manifest with
   * this reader instead of adding a dependency.
   */
  static final class MiniJson {

    private MiniJson() {}

    static Object parse(Path path) {
      try {
        return new Reader(Files.readString(path)).parseValue();
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }

    private static final class Reader {
      private final String text;
      private int pos;

      Reader(String text) {
        this.text = text;
      }

      Object parseValue() {
        skipWhitespace();
        char c = peek();
        return switch (c) {
          case '{' -> parseObject();
          case '[' -> parseArray();
          case '"' -> parseString();
          case 't' -> expect("true");
          case 'f' -> expect("false");
          case 'n' -> expect("null");
          default -> parseNumber();
        };
      }

      private Map<String, Object> parseObject() {
        Map<String, Object> out = new LinkedHashMap<>();
        expect('{');
        skipWhitespace();
        if (peek() == '}') {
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
          char c = next();
          if (c == '}') {
            return out;
          }
          if (c != ',') {
            throw new FormatException("expected ',' or '}' at offset " + pos);
          }
        }
      }

      private List<Object> parseArray() {
        List<Object> out = new ArrayList<>();
        expect('[');
        skipWhitespace();
        if (peek() == ']') {
          pos++;
          return out;
        }
        while (true) {
          out.add(parseValue());
          skipWhitespace();
          char c = next();
          if (c == ']') {
            return out;
          }
          if (c != ',') {
            throw new FormatException("expected ',' or ']' at offset " + pos);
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
            char escaped = text.charAt(pos++);
            switch (escaped) {
              case 'n' -> out.append('\n');
              case 't' -> out.append('\t');
              case 'r' -> out.append('\r');
              case 'b' -> out.append('\b');
              case 'f' -> out.append('\f');
              case 'u' -> {
                out.append((char) Integer.parseInt(text.substring(pos, pos + 4), 16));
                pos += 4;
              }
              default -> out.append(escaped);
            }
          } else {
            out.append(c);
          }
        }
      }

      private Object parseNumber() {
        int start = pos;
        while (pos < text.length() && "-+.eE0123456789".indexOf(text.charAt(pos)) >= 0) {
          pos++;
        }
        String raw = text.substring(start, pos);
        try {
          return Long.parseLong(raw);
        } catch (NumberFormatException ignored) {
          return Double.parseDouble(raw);
        }
      }

      private Object expect(String literal) {
        if (!text.startsWith(literal, pos)) {
          throw new FormatException("expected " + literal + " at offset " + pos);
        }
        pos += literal.length();
        return switch (literal) {
          case "true" -> Boolean.TRUE;
          case "false" -> Boolean.FALSE;
          default -> null;
        };
      }

      private void expect(char c) {
        char seen = next();
        if (seen != c) {
          throw new FormatException(
              "expected '" + c + "' at offset " + pos + ", got '" + seen + "'");
        }
      }

      private char next() {
        if (pos >= text.length()) {
          throw new FormatException("unexpected end of JSON");
        }
        return text.charAt(pos++);
      }

      private char peek() {
        if (pos >= text.length()) {
          throw new FormatException("unexpected end of JSON");
        }
        return text.charAt(pos);
      }

      private void skipWhitespace() {
        while (pos < text.length() && Character.isWhitespace(text.charAt(pos))) {
          pos++;
        }
      }
    }
  }
}
