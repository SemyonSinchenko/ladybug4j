package io.github.semyonsinchenko.ladybug4j.storage.wal;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Test-side loader and validator for {@code wal-ledger.json}: every entry must cite its pinned
 * v0.22.1 source, its establishing fixtures and tests, and - for observed-byte claims - the exact
 * bytes of a corpus fixture. Validation fails on any missing reference so the ledger cannot
 * silently lose its evidence.
 */
final class WalLedger {

  record Entry(
      String id,
      String kind,
      String sourcePath,
      String sourceTag,
      String sourceSymbol,
      String layout,
      Map<String, Object> observed,
      List<String> fixtures,
      List<String> tests) {}

  private final List<Entry> entries;

  private WalLedger(List<Entry> entries) {
    this.entries = List.copyOf(entries);
  }

  static WalLedger load(Path ledgerFile) {
    try {
      return parse(Files.readString(ledgerFile));
    } catch (IOException e) {
      throw new UncheckedIOException("WAL ledger missing: " + ledgerFile, e);
    }
  }

  /** Parses and validates the ledger document; throws {@link AssertionError} on any defect. */
  static WalLedger parse(String json) {
    Map<String, Object> document = WalFixtures.jsonText(json);
    List<Entry> parsed = new ArrayList<>();
    Object entries = document.get("entries");
    if (!(entries instanceof List<?> list) || list.isEmpty()) {
      throw new AssertionError("WAL ledger carries no entries");
    }
    for (Object item : list) {
      Map<String, Object> entry = cast(item);
      String id = requireText(entry, "id");
      Object kind = entry.get("kind");
      if (kind == null || String.valueOf(kind).isBlank()) {
        throw new AssertionError("entry " + id + ": missing kind");
      }
      Map<String, Object> source = cast(entry.get("source"));
      if (source == null) {
        throw new AssertionError("entry " + id + ": missing source reference");
      }
      for (String key : new String[] {"path", "tag", "symbol"}) {
        if (source.get(key) == null || String.valueOf(source.get(key)).isBlank()) {
          throw new AssertionError("entry " + id + ": source reference misses " + key);
        }
      }
      if (!"v0.22.1".equals(source.get("tag"))) {
        throw new AssertionError("entry " + id + ": source is not pinned to v0.22.1");
      }
      requireText(entry, "layout");
      List<String> fixtures = strings(entry.get("fixtures"));
      if (fixtures.isEmpty()) {
        throw new AssertionError("entry " + id + ": missing fixture reference");
      }
      List<String> tests = strings(entry.get("tests"));
      if (tests.isEmpty()) {
        throw new AssertionError("entry " + id + ": missing establishing test reference");
      }
      Map<String, Object> observed = cast(entry.get("observed"));
      parsed.add(
          new Entry(
              id,
              String.valueOf(kind),
              String.valueOf(source.get("path")),
              String.valueOf(source.get("tag")),
              String.valueOf(source.get("symbol")),
              String.valueOf(entry.get("layout")),
              observed,
              List.copyOf(fixtures),
              List.copyOf(tests)));
    }
    return new WalLedger(parsed);
  }

  List<Entry> entries() {
    return entries;
  }

  /** Verifies fixture references and observed-byte claims against the corpus on disk. */
  void verifyAgainst(WalFixturesAccess fixtures) {
    for (Entry entry : entries) {
      for (String fixture : entry.fixtures()) {
        if (!Files.exists(WalFixtures.ROOT.resolve(fixture))) {
          throw new AssertionError("entry " + entry.id() + ": fixture missing: " + fixture);
        }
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
  interface WalFixturesAccess {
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
      throw new AssertionError("entry " + entry.get("id") + ": missing " + key);
    }
    return String.valueOf(value);
  }

  @SuppressWarnings("unchecked")
  private static List<String> strings(Object value) {
    if (!(value instanceof List<?> list)) {
      return List.of();
    }
    return (List<String>) list;
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> cast(Object value) {
    return (Map<String, Object>) value;
  }
}
