package io.github.semyonsinchenko.ladybug4j.function.string;

import static org.junit.jupiter.api.Assertions.*;

import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

class StringFixtureCoverageTest {
  private static final Path ROOT = Path.of("../fixtures/native-v49/string-kernels").normalize();
  private static final Pattern FIELD = Pattern.compile("\"([^\"]+)\":(null|true|false|-?[0-9]+)");
  private static final String[] VALUES = {
    "", "ascii", "café", "漢字", "🙂", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaab", "a".repeat(400)
  };

  @Test
  void manifestStructurallyProvesRequiredCorpusAndCommittedHashes() throws Exception {
    String manifest = Files.readString(ROOT.resolve("string-kernel-manifest.json"));
    assertTrue(manifest.contains("ladybug4j.string-kernel-fixture-manifest/2"));
    assertTrue(manifest.contains("\"databaseBytes\": \"committed-oracle-artifact\""));
    for (String kind :
        List.of(
            "empty",
            "ascii",
            "multibyte-latin",
            "multibyte-cjk",
            "multibyte-emoji",
            "adversarial-repeated-prefix",
            "long",
            "null",
            "invalid-utf8")) {
      assertTrue(manifest.contains("\"" + kind + "\""), kind);
    }
    assertTrue(manifest.contains("\"distinctValues\": 5000"));
    assertTrue(manifest.contains("\"minimumValueBytes\": 81"));
    assertTrue(
        manifest.contains(
            "\"source\": \"oracle-storage-layout.jsonl from v0.22.1 storage_info('strings')\""));
    assertTrue(manifest.contains("\"dictionaryEntries\": 5007"));
    assertTrue(manifest.contains("\"dataBytes\": 405450"));
    assertTrue(manifest.contains("\"dataStartPage\": 9"));
    assertTrue(manifest.contains("\"dataPages\": 99"));
    assertTrue(manifest.contains("\"crossesPageBoundary\": true"));
    for (String file :
        List.of(
            "string-kernel-db",
            "oracle-equals.jsonl",
            "oracle-contains.jsonl",
            "oracle-row-hashes.jsonl",
            "oracle-constant-hashes.jsonl",
            "oracle-prefix-hashes.jsonl",
            "oracle-storage-layout.jsonl")) {
      assertManifestHash(manifest, file);
    }
  }

  @Test
  void capturedNativeStorageInfoProvesDictionaryDataCrossesPages() throws Exception {
    String layout = Files.readString(ROOT.resolve("oracle-storage-layout.jsonl"));
    assertTrue(
        layout.contains(
            "\"column_name\":\"value_data\",\"data_type\":\"UINT8\",\"start_page_idx\":9,\"num_pages\":99,\"num_values\":405450"));
    assertTrue(
        layout.contains(
            "\"column_name\":\"value_offset\",\"data_type\":\"UINT64\",\"start_page_idx\":6,\"num_pages\":3,\"num_values\":5007"));
    assertTrue(
        layout.contains(
            "\"column_name\":\"value_index\",\"data_type\":\"UINT32\",\"start_page_idx\":4,\"num_pages\":2,\"num_values\":5008"));
  }

  @Test
  void prefixHashesAreCapturedForEveryBlockAndTailLength() throws Exception {
    String alphabet = "abcdefghijklmnopqrstuvwxyz";
    List<String> lines = Files.readAllLines(ROOT.resolve("oracle-prefix-hashes.jsonl"));
    assertEquals(26, lines.size());
    for (int length = 0; length <= 25; length++) {
      String line = lines.get(length);
      assertEquals(length, number(line, "length"));
      assertEquals(unsigned(numberText(line, "hash")), hash(alphabet.substring(0, length)));
    }
  }

  @Test
  void scalarKernelsAgreeWithEveryCapturedNativeEdgeResult() throws Exception {
    List<String> equals = Files.readAllLines(ROOT.resolve("oracle-equals.jsonl"));
    List<String> contains = Files.readAllLines(ROOT.resolve("oracle-contains.jsonl"));
    List<String> hashes = Files.readAllLines(ROOT.resolve("oracle-row-hashes.jsonl"));
    assertEquals(8, equals.size());
    assertEquals(8, contains.size());
    assertEquals(8, hashes.size());
    String longNeedle = "this needle is deliberately longer than every short value";
    for (int id = 0; id < 7; id++) {
      assertEquals(id, number(equals.get(id), "id"));
      assertEquals(id == 1, bool(equals.get(id), "eq"));
      assertEquals(id == 5, bool(contains.get(id), "repeated"));
      // Native finds no empty needle; Ladybug4j finds it in every value (change 135.17, D4).
      assertFalse(bool(contains.get(id), "empty"));
      assertTrue(contains(VALUES[id], ""), "empty needle in row " + id);
      assertEquals(contains(VALUES[id], longNeedle), bool(contains.get(id), "over"));
      assertEquals(unsigned(numberText(hashes.get(id), "hash")), hash(VALUES[id]));
    }
    assertNull(nullableBool(equals.get(7), "eq"));
    assertNull(nullableBool(contains.get(7), "repeated"));
    assertNull(nullableBool(contains.get(7), "empty"));
    assertNull(nullableBool(contains.get(7), "over"));
    assertEquals(NativeFormat.HASH_NULL, unsigned(numberText(hashes.get(7), "hash")));

    String constants = Files.readString(ROOT.resolve("oracle-constant-hashes.jsonl")).trim();
    assertEquals(hash(""), unsigned(numberText(constants, "emptyHash")));
    assertEquals(hash("a"), unsigned(numberText(constants, "aHash")));
    assertEquals(hash("é"), unsigned(numberText(constants, "accentHash")));
    assertEquals(hash("🙂"), unsigned(numberText(constants, "emojiHash")));
    assertEquals(
        hash("abcdefghijklmnopqrstuvwxyz"), unsigned(numberText(constants, "alphabetHash")));
  }

  private static boolean contains(String haystack, String needle) {
    MemorySegment left = view(haystack), right = view(needle);
    return StringKernels.contains(
        left,
        0,
        Math.toIntExact(left.byteSize()),
        right,
        0,
        Math.toIntExact(right.byteSize()),
        null);
  }

  private static long hash(String value) {
    MemorySegment bytes = view(value);
    return StringKernels.hash(bytes, 0, Math.toIntExact(bytes.byteSize()), null);
  }

  private static MemorySegment view(String value) {
    return MemorySegment.ofArray(value.getBytes(StandardCharsets.UTF_8));
  }

  private static boolean bool(String json, String name) {
    return Boolean.parseBoolean(numberText(json, name));
  }

  private static Boolean nullableBool(String json, String name) {
    String text = numberText(json, name);
    return text.equals("null") ? null : Boolean.valueOf(text);
  }

  private static long number(String json, String name) {
    return Long.parseLong(numberText(json, name));
  }

  private static long unsigned(String text) {
    return Long.parseUnsignedLong(text);
  }

  private static String numberText(String json, String name) {
    Matcher m = FIELD.matcher(json);
    while (m.find()) if (m.group(1).equals(name)) return m.group(2);
    throw new AssertionError("missing " + name + " in " + json);
  }

  private static void assertManifestHash(String manifest, String file) throws Exception {
    String marker = "\"" + file + "\": {";
    int entry = manifest.indexOf(marker);
    assertTrue(entry >= 0, file);
    int at = manifest.indexOf("\"sha256\": \"", entry) + 11;
    assertEquals(manifest.substring(at, at + 64), sha256(ROOT.resolve(file)), file);
  }

  private static String sha256(Path path) throws Exception {
    return HexFormat.of()
        .formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)));
  }
}
