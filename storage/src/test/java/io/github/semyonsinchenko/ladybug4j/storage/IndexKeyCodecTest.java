package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
    assertEquals(16, IndexKeyCodec.entrySize(IndexKeyType.INT64));
    assertEquals(14, IndexKeyCodec.slotCapacity(IndexKeyType.INT64));
    assertEquals(256, IndexKeyCodec.slotStride(IndexKeyType.INT64));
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
    assertEquals("8000000000000000", hex(IndexKeyCodec.encodeIntegral64(0)));
    assertEquals("7fffffffffffffff", hex(IndexKeyCodec.encodeIntegral64(-1)));
    assertEquals("ffffffffffffffff", hex(IndexKeyCodec.encodeIntegral64(Long.MAX_VALUE)));
    assertEquals("80000000", hex(IndexKeyCodec.encodeIntegral32(0)));
    assertEquals("7fffffff", hex(IndexKeyCodec.encodeIntegral32(-1)));
    assertEquals(
        "6101006200", hex(IndexKeyCodec.encodeString("a\u0000b".getBytes(StandardCharsets.UTF_8))));
    assertTrue(
        IndexKeyCodec.compareUnsigned(new byte[] {(byte) 0x80}, new byte[] {(byte) 0xFF}) < 0);
    assertTrue(IndexKeyCodec.compareUnsigned(new byte[] {0x01}, new byte[] {0x01, 0x00}) < 0);
  }

  @Test
  void aKeyThatHashesToTheNullSentinelIsStillARealKey() {
    long key = 8273811411650234755L;
    long hash = IndexKeyCodec.murmurHash64(key);
    assertEquals(IndexKeyCodec.NULL_HASH, hash);
    assertEquals(0xFF, IndexKeyCodec.subIndex(hash));
    assertEquals(0xFF, IndexKeyCodec.fingerprint(hash));
  }

  private static String hex(byte[] bytes) {
    return java.util.HexFormat.of().formatHex(bytes);
  }
}
