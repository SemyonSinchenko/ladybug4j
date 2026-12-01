package io.github.semyonsinchenko.ladybug4j.function.string;

import static org.junit.jupiter.api.Assertions.*;

import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

class StringKernelsTest {
  @Test
  void scalarEqualityContainsAndInvalidBytesUseExactByteSemantics() {
    assertTrue(equalsBytes(new byte[] {}, new byte[] {}));
    assertTrue(
        equalsBytes("漢字".getBytes(StandardCharsets.UTF_8), "漢字".getBytes(StandardCharsets.UTF_8)));
    assertFalse(equalsBytes(new byte[] {(byte) 0xff}, new byte[] {(byte) 0xfe}));
    // Every value contains the empty needle, beyond native (change 135.17, D4).
    assertTrue(contains("".getBytes(StandardCharsets.UTF_8), new byte[] {}));
    assertTrue(contains("abc".getBytes(StandardCharsets.UTF_8), new byte[] {}));
    assertTrue(contains("漢字".getBytes(StandardCharsets.UTF_8), new byte[] {}));
    assertFalse(contains(new byte[] {}, new byte[] {'a'}));
    assertFalse(contains(new byte[] {'a'}, new byte[] {'a', 'b'}));
    assertTrue(
        contains(
            "xxcaféyy".getBytes(StandardCharsets.UTF_8), "café".getBytes(StandardCharsets.UTF_8)));
    assertTrue(contains(new byte[] {1, (byte) 0xff, 2}, new byte[] {(byte) 0xff, 2}));
  }

  @Test
  void nativeHashMatchesOracleForEveryBlockAndTailLength() throws Exception {
    String alphabet = "abcdefghijklmnopqrstuvwxyz";
    List<String> captured =
        Files.readAllLines(
            Path.of("../fixtures/native-v49/string-kernels/oracle-prefix-hashes.jsonl"));
    assertEquals(26, captured.size());
    for (int length = 0; length <= 25; length++) {
      String line = captured.get(length);
      assertEquals(length, longField(line, "length"), "length=" + length);
      byte[] bytes = alphabet.substring(0, length).getBytes(StandardCharsets.UTF_8);
      assertEquals(
          Long.parseUnsignedLong(longFieldText(line, "hash")), hash(bytes), "length=" + length);
    }
    assertEquals(0x73d06351edd60aacL, hash("🙂".getBytes(StandardCharsets.UTF_8)));
    assertEquals(NativeFormat.HASH_NULL, StringKernels.hash(true, null));
  }

  @Test
  void adversarialRepeatedPrefixAndFinalMatch() {
    byte[] haystack = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaab".getBytes(StandardCharsets.UTF_8);
    assertTrue(contains(haystack, "aaaaab".getBytes(StandardCharsets.UTF_8)));
    assertTrue(contains(haystack, "ab".getBytes(StandardCharsets.UTF_8)));
    assertFalse(contains(haystack, "aaaaac".getBytes(StandardCharsets.UTF_8)));
  }

  @Test
  void kernelsStayInsideMisalignedSlicesAndRejectRangesPastThem() {
    byte[] haystack = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaab".getBytes(StandardCharsets.UTF_8);
    byte[] needle = "ab".getBytes(StandardCharsets.UTF_8);
    MemorySegment exactHaystack = MemorySegment.ofArray(haystack);
    MemorySegment exactNeedle = MemorySegment.ofArray(needle);
    byte[] backing = new byte[haystack.length + 5];
    System.arraycopy(haystack, 0, backing, 3, haystack.length);
    MemorySegment misaligned = MemorySegment.ofArray(backing).asSlice(3, haystack.length);
    assertTrue(
        StringKernels.equals(
            misaligned, 0, haystack.length, exactHaystack, 0, haystack.length, null));
    assertTrue(
        StringKernels.contains(
            misaligned, 0, haystack.length, exactNeedle, 0, needle.length, null));
    assertThrows(
        IndexOutOfBoundsException.class,
        () ->
            StringKernels.equals(
                exactHaystack, 0, haystack.length, exactNeedle, 0, needle.length + 1, null));
    assertThrows(
        IndexOutOfBoundsException.class,
        () ->
            StringKernels.contains(
                exactHaystack, 0, haystack.length, exactNeedle, 0, needle.length + 1, null));
  }

  private static long longField(String json, String name) {
    return Long.parseLong(longFieldText(json, name));
  }

  private static String longFieldText(String json, String name) {
    int at = json.indexOf("\"" + name + "\":");
    if (at < 0) throw new AssertionError("missing " + name + " in " + json);
    int start = at + name.length() + 3;
    int end = start;
    while (end < json.length() && json.charAt(end) >= '0' && json.charAt(end) <= '9') {
      end++;
    }
    return json.substring(start, end);
  }

  private static boolean equalsBytes(byte[] a, byte[] b) {
    return StringKernels.equals(
        MemorySegment.ofArray(a), 0, a.length, MemorySegment.ofArray(b), 0, b.length, null);
  }

  private static boolean contains(byte[] h, byte[] n) {
    return StringKernels.contains(
        MemorySegment.ofArray(h), 0, h.length, MemorySegment.ofArray(n), 0, n.length, null);
  }

  private static long hash(byte[] bytes) {
    return StringKernels.hash(MemorySegment.ofArray(bytes), 0, bytes.length, null);
  }
}
