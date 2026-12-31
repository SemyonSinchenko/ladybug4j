package io.github.semyonsinchenko.ladybug4j.codegen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.CRC32C;
import org.junit.jupiter.api.Test;

/** The stage profile file format: round trip, and every malformed file rejected whole. */
class StageProfileTest {

  static String digest(int i) {
    return StageProfileStore.sha256("key " + i);
  }

  private static List<StageProfile.Entry> entries(int count) {
    List<StageProfile.Entry> entries = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      entries.add(new StageProfile.Entry(digest(i), 1_000L * i, i, 2 * i, 20_000 + i));
    }
    return entries;
  }

  @Test
  void aProfileRoundTrips() {
    for (int count : new int[] {0, 1, 3, StageProfile.MAX_RECORDS}) {
      List<StageProfile.Entry> entries = entries(count);
      byte[] bytes = StageProfile.encode(entries);
      assertEquals(16 + count * StageProfile.RECORD_BYTES + 4, bytes.length);
      assertEquals(entries, StageProfile.decode(bytes));
    }
  }

  @Test
  void everyTruncationIsRejected() {
    byte[] bytes = StageProfile.encode(entries(3));
    for (int length = 0; length < bytes.length; length++) {
      assertNull(StageProfile.decode(Arrays.copyOf(bytes, length)), "length " + length);
    }
  }

  @Test
  void everyBitFlipIsRejected() {
    byte[] bytes = StageProfile.encode(entries(2));
    for (int bit = 0; bit < 8 * bytes.length; bit++) {
      byte[] flipped = bytes.clone();
      flipped[bit / 8] ^= (byte) (1 << (bit % 8));
      assertNull(StageProfile.decode(flipped), "bit " + bit);
    }
  }

  /** A file with a valid checksum over a header or records that break the format. */
  private static byte[] withChecksum(byte[] body) {
    byte[] file = Arrays.copyOf(body, body.length + 4);
    CRC32C crc = new CRC32C();
    crc.update(body);
    ByteBuffer.wrap(file, body.length, 4)
        .order(ByteOrder.LITTLE_ENDIAN)
        .putInt((int) crc.getValue());
    return file;
  }

  private static byte[] body(byte[] file) {
    return Arrays.copyOf(file, file.length - 4);
  }

  @Test
  void aWrongVersionAnOversizedCountOrADuplicateIsRejectedEvenWithAValidChecksum() {
    byte[] valid = StageProfile.encode(entries(2));
    byte[] version = body(valid);
    ByteBuffer.wrap(version).order(ByteOrder.LITTLE_ENDIAN).putInt(8, 2);
    assertNull(StageProfile.decode(withChecksum(version)));

    byte[] count = body(valid);
    ByteBuffer.wrap(count).order(ByteOrder.LITTLE_ENDIAN).putInt(12, StageProfile.MAX_RECORDS + 1);
    assertNull(StageProfile.decode(withChecksum(count)));

    byte[] duplicate = body(valid);
    System.arraycopy(duplicate, 16, duplicate, 16 + StageProfile.RECORD_BYTES, 32);
    assertNull(StageProfile.decode(withChecksum(duplicate)));

    byte[] negative = body(valid);
    ByteBuffer.wrap(negative).order(ByteOrder.LITTLE_ENDIAN).putLong(16 + 32, -1);
    assertNull(StageProfile.decode(withChecksum(negative)));
  }

  @Test
  void moreRecordsThanTheBoundAreNotWritten() {
    assertThrows(
        IllegalArgumentException.class,
        () -> StageProfile.encode(entries(StageProfile.MAX_RECORDS + 1)));
  }
}
