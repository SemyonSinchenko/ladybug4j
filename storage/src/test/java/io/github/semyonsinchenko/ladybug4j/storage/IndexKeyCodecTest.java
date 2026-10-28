package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class IndexKeyCodecTest {

  @Test
  void nativeHashFingerprintAndGeometryMatchTheReferenceDecoder() {
    long hash = IndexKeyCodec.murmurHash64(1745);
    assertEquals(0x00b86df6750dba00L, hash);
    assertEquals(0, IndexKeyCodec.subIndex(hash));
    assertEquals(184, IndexKeyCodec.fingerprint(hash));
    assertEquals(16, IndexKeyCodec.entrySize(IndexKeyEncoding.INT64));
    assertEquals(14, IndexKeyCodec.slotCapacity(IndexKeyEncoding.INT64));
    assertEquals(256, IndexKeyCodec.slotStride(IndexKeyEncoding.INT64));
  }

  @Test
  void primarySlotIsPromotedBelowTheNextSplitSlot() {
    // HashIndexUtils::getPrimarySlotIdForHash: hash & levelMask, then hash & higherLevelMask when
    // that slot was already split. 13 = 0b1101: level-2 slot 1, level-3 slot 5.
    assertEquals(1, IndexKeyCodec.primarySlot(13, 2, 0));
    assertEquals(1, IndexKeyCodec.primarySlot(13, 2, 1));
    assertEquals(5, IndexKeyCodec.primarySlot(13, 2, 2));
    assertEquals(3, IndexKeyCodec.primarySlot(11, 2, 3));
    assertEquals(11, IndexKeyCodec.primarySlot(11, 3, 4));
  }

  @Test
  void stringHashMatchesThePinnedEightByteCombine() {
    assertEquals(
        0x3294c0b493ab551cL,
        IndexKeyCodec.hashString(MemorySegment.ofArray("Alice".getBytes(StandardCharsets.UTF_8))));
    assertEquals(
        0x4401c8a351731f0bL,
        IndexKeyCodec.hashString(MemorySegment.ofArray("Bob".getBytes(StandardCharsets.UTF_8))));
    assertEquals(0, IndexKeyCodec.hashString(MemorySegment.ofArray(new byte[0])));
    assertEquals(50, IndexKeyCodec.subIndex(0x3294c0b493ab551cL));
    assertEquals(148, IndexKeyCodec.fingerprint(0x3294c0b493ab551cL));
  }

  @Test
  void orderPreservingIntegralAndStringEncodingsAreNative() {
    try (MemoryScope scope = MemoryScope.create("index-key-codec", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(16L * 1024 * 1024, new MemoryMetrics());
      assertEquals("8000000000000000", encodeLong(governor, scope, 0));
      assertEquals("7fffffffffffffff", encodeLong(governor, scope, -1));
      assertEquals("ffffffffffffffff", encodeLong(governor, scope, Long.MAX_VALUE));
      assertEquals("0000000000000000", encodeLong(governor, scope, Long.MIN_VALUE));
      assertEquals("80000000", encodeInt(governor, scope, 0));
      assertEquals("7fffffff", encodeInt(governor, scope, -1));
      assertEquals("6101006200", encodeString(governor, scope, "a\u0000b"));
      assertEquals("01016100", encodeString(governor, scope, "\u0001a"));
      assertEquals("00", encodeString(governor, scope, ""));
    }
    assertTrue(
        IndexKeyCodec.compareUnsigned(new byte[] {(byte) 0x80}, 1, new byte[] {(byte) 0xFF}, 1)
            < 0);
    assertTrue(IndexKeyCodec.compareUnsigned(new byte[] {0x01}, 1, new byte[] {0x01, 0x00}, 2) < 0);
  }

  @Test
  void encodedKeysAreWrittenAtTheRequestedOffsetWithoutTouchingNeighbours() {
    try (MemoryScope scope = MemoryScope.create("index-key-offset", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(16L * 1024 * 1024, new MemoryMetrics());
      try (ValueVector key = IndexStoreSmokeTest.longVector(governor, scope, 1)) {
        byte[] destination = new byte[12];
        java.util.Arrays.fill(destination, (byte) 0x5A);
        IndexKeyCodec.encodeInto(key, 0, IndexKeyEncoding.INT64, destination, 2);
        assertEquals("5a5a80000000000000015a5a", hex(destination));
      }
    }
  }

  @Test
  void aKeyThatHashesToTheNullSentinelIsStillARealKey() {
    long key = 8273811411650234755L;
    long hash = IndexKeyCodec.murmurHash64(key);
    assertEquals(NativeFormat.HASH_NULL, hash);
    assertEquals(0xFF, IndexKeyCodec.subIndex(hash));
    assertEquals(0xFF, IndexKeyCodec.fingerprint(hash));
  }

  private static String encodeLong(MemoryGovernor governor, MemoryScope scope, long value) {
    try (ValueVector key = IndexStoreSmokeTest.longVector(governor, scope, value)) {
      return encode(key, IndexKeyEncoding.INT64);
    }
  }

  private static String encodeInt(MemoryGovernor governor, MemoryScope scope, int value) {
    try (ValueVector key = IndexStoreSmokeTest.intVector(governor, scope, value)) {
      return encode(key, IndexKeyEncoding.DATE);
    }
  }

  private static String encodeString(MemoryGovernor governor, MemoryScope scope, String value) {
    try (ValueVector key = IndexStoreSmokeTest.stringVector(governor, scope, value)) {
      return encode(key, IndexKeyEncoding.STRING);
    }
  }

  private static String encode(ValueVector key, IndexKeyEncoding type) {
    byte[] out = new byte[IndexKeyCodec.encodedLength(key, 0, type)];
    IndexKeyCodec.encodeInto(key, 0, type, out, 0);
    return hex(out);
  }

  private static String hex(byte[] bytes) {
    return java.util.HexFormat.of().formatHex(bytes);
  }
}
