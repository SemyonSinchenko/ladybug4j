package io.github.semyonsinchenko.ladybug4j.bolt;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** PackStream encoding and decoding, chunk framing, and the reader's bounds on hostile input. */
class PackStreamTest {

  private static Object roundTrip(Object value) {
    PackStreamWriter out = new PackStreamWriter(4);
    out.value(value);
    PackStreamReader reader = new PackStreamReader(out.buffer(), out.length());
    Object decoded = reader.value();
    assertTrue(reader.atEnd());
    return decoded;
  }

  private static byte[] encoded(Object value) {
    PackStreamWriter out = new PackStreamWriter(4);
    out.value(value);
    return Arrays.copyOf(out.buffer(), out.length());
  }

  @Test
  void integersTakeTheSmallestMarkerAndRoundTrip() {
    assertArrayEquals(new byte[] {0x01}, encoded(1L));
    assertArrayEquals(new byte[] {(byte) 0xF0}, encoded(-16L));
    assertArrayEquals(new byte[] {(byte) 0xC8, (byte) 0xEF}, encoded(-17L));
    assertArrayEquals(new byte[] {(byte) 0xC9, 0x00, (byte) 0x80}, encoded(128L));
    assertArrayEquals(new byte[] {(byte) 0xCA, 0x00, 0x00, (byte) 0x80, 0x00}, encoded(32768L));
    for (long value :
        new long[] {
          0,
          -1,
          127,
          -128,
          32767,
          -32768,
          Integer.MAX_VALUE,
          Integer.MIN_VALUE,
          Long.MAX_VALUE,
          Long.MIN_VALUE,
          1L << 40
        }) {
      assertEquals(value, roundTrip(value));
    }
  }

  @Test
  void everyValueKindRoundTrips() {
    Map<String, Object> map = new LinkedHashMap<>();
    map.put("a", 1L);
    map.put("b", List.of("x", true, 2.5));
    map.put("c", null);
    assertEquals(map, roundTrip(map));
    assertEquals("ü€𝄞", roundTrip("ü€𝄞"));
    assertEquals("", roundTrip(""));
    assertArrayEquals(new byte[] {1, 2, 3}, (byte[]) roundTrip(new byte[] {1, 2, 3}));
    assertEquals(Double.NaN, roundTrip(Double.NaN));
    assertEquals(false, roundTrip(false));
    PackStreamReader.Structure node =
        new PackStreamReader.Structure(0x4E, List.of(1L, List.of("L"), Map.of(), "0:1"));
    assertEquals(node, roundTrip(node));
    String long16 = "x".repeat(300);
    assertEquals(long16, roundTrip(long16));
    List<Object> big = new ArrayList<>();
    for (int i = 0; i < 70_000; i++) {
      big.add((long) i);
    }
    assertEquals(big, roundTrip(big));
  }

  @Test
  void hostileInputFailsWithAProtocolError() {
    // A string declaring 16 bytes with 2 present.
    assertThrows(BoltProtocolException.class, () -> decode(0xD0, 16, 'a', 'b'));
    // A list declaring 2^31 elements.
    assertThrows(BoltProtocolException.class, () -> decode(0xD6, 0x80, 0, 0, 0));
    // Malformed UTF-8.
    assertThrows(BoltProtocolException.class, () -> decode(0x82, 0xC3, 0x28));
    // An unknown marker.
    assertThrows(BoltProtocolException.class, () -> decode(0xC7));
    // A map key that is not a string.
    assertThrows(BoltProtocolException.class, () -> decode(0xA1, 0x01, 0x01));
    // Lists nested beyond the depth limit.
    int[] deep = new int[100];
    Arrays.fill(deep, 0x91);
    assertThrows(BoltProtocolException.class, () -> decode(deep));
    // Truncated integer.
    assertThrows(BoltProtocolException.class, () -> decode(0xCB, 0, 0));
  }

  private static Object decode(int... bytes) {
    byte[] raw = new byte[bytes.length];
    for (int i = 0; i < bytes.length; i++) {
      raw[i] = (byte) bytes[i];
    }
    return new PackStreamReader(raw, raw.length).value();
  }

  @Test
  void largeMessagesAreSplitIntoChunksAndJoinedBack() throws Exception {
    byte[] message = new byte[150_000];
    for (int i = 0; i < message.length; i++) {
      message[i] = (byte) i;
    }
    ByteArrayOutputStream framed = new ByteArrayOutputStream();
    BoltConnection.writeChunked(framed, message, 0, message.length);
    byte[] bytes = framed.toByteArray();
    assertEquals(message.length + 2 * 3 + 2, bytes.length);
    assertEquals(0xFF, bytes[0] & 0xFF);
    assertEquals(0xFF, bytes[1] & 0xFF);
    assertArrayEquals(message, BoltConnection.unchunk(bytes, 0, bytes.length));
  }
}
