package io.github.semyonsinchenko.ladybug4j.storage.wal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import org.junit.jupiter.api.Test;

/**
 * Golden tests for the pinned checksum port. Every vector below is byte-verified native output: the
 * covered bytes and stored checksum words of objects in oracle-produced v0.22.1 WAL fixtures, which
 * the Java port must reproduce exactly. Record objects include the owner-catalog trailer. The
 * vectors span the object-length remainder classes {0, 1, 2, 4, 5, 6, 7}; the committed fixture
 * corpus covers all eight classes in {@link WalFixtureChecksumTest}.
 */
class WalChecksumTest {

  /** Header content of enabled/insert-single-tx.wal (checksums enabled). */
  private static final byte[] NATIVE_HEADER = {
    (byte) 0x9F,
    (byte) 0x93,
    0x15,
    0x3E,
    (byte) 0xA0,
    0x51,
    (byte) 0xF9,
    (byte) 0x9E,
    0x56,
    0x47,
    (byte) 0x9B,
    (byte) 0xB2,
    0x10,
    (byte) 0xD9,
    0x61,
    0x11,
    0x01
  };

  private static final long NATIVE_HEADER_CHECKSUM = 0xC0960820E33D0EC9L;

  /**
   * BEGIN_TRANSACTION record object (17 covered bytes, remainder 1): enabled/alter-table.wal @25.
   */
  private static final byte[] BEGIN_FRAME = {
    0x09, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
    0x00
  };

  private static final long BEGIN_FRAME_CHECKSUM = 0x9938CB05C530539AL;

  /**
   * CHECKPOINT record object (25 covered bytes, remainder 1):
   * enabled/pinned-checkpoint-final.wal @180.
   */
  private static final byte[] CHECKPOINT_FRAME = {
    0x11,
    0x00,
    0x00,
    0x00,
    0x00,
    0x00,
    0x00,
    0x00,
    (byte) 0xFE,
    0x02,
    0x00,
    0x00,
    0x00,
    0x00,
    0x00,
    0x00,
    0x00,
    0x00,
    0x00,
    0x00,
    0x00,
    0x00,
    0x00,
    0x00,
    0x00
  };

  private static final long CHECKPOINT_FRAME_CHECKSUM = 0xA28308FC420CBB65L;

  /**
   * DROP_CATALOG_ENTRY record object (26 covered bytes, remainder 2):
   * enabled/multi-tx-mixed.wal @2346.
   */
  private static final byte[] DROP_CATALOG_FRAME = {
    0x12, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x10, 0x03, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
    0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00
  };

  private static final long DROP_CATALOG_FRAME_CHECKSUM = 0x3AD439A9E06DDDA9L;

  /**
   * NODE_DELETION record object (64 covered bytes, remainder 0): enabled/multi-tx-mixed.wal @1597.
   */
  private static final byte[] NODE_DELETION_FRAME = {
    0x38, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x1F, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
    0x00, 0x05, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x32, 0x14, 0x00, 0x01, 0x00, 0x00, 0x00,
    0x00, 0x00, 0x00, 0x00, 0x00, 0x32, 0x14, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x03, 0x00, 0x00,
    0x00, 0x00, 0x00, 0x00, 0x00, 0x50, 0x30, 0x35, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00
  };

  private static final long NODE_DELETION_FRAME_CHECKSUM = 0x485EB647F28B3B1AL;

  /**
   * UPDATE_SEQUENCE_NAMED record object (45 covered bytes, remainder 5):
   * enabled/multi-tx-mixed.wal @1494.
   */
  private static final byte[] UPDATE_SEQUENCE_NAMED_FRAME = {
    0x25, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x13, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
    0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x04, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
    0x00, 0x73, 0x65, 0x71, 0x31, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00
  };

  private static final long UPDATE_SEQUENCE_NAMED_FRAME_CHECKSUM = 0x1BF023CEA292AF8CL;

  /**
   * REL_DETACH_DELETE record object (62 covered bytes, remainder 6):
   * enabled/multi-tx-mixed.wal @1669.
   */
  private static final byte[] REL_DETACH_DELETE_FRAME = {
    0x36, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x22, 0x04, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
    0x00, 0x00, 0x2A, 0x0E, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x2A, 0x0E,
    0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x05, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
    0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00
  };

  private static final long REL_DETACH_DELETE_FRAME_CHECKSUM = 0x73A933DE8791B6F3L;

  /**
   * ALTER_TABLE_ENTRY record object (55 covered bytes, remainder 7): enabled/alter-table.wal @291.
   */
  private static final byte[] ALTER_TABLE_FRAME = {
    0x2F, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x11, 0x0D, 0x05, 0x00, 0x00, 0x00, 0x00, 0x00,
    0x00, 0x00, 0x4B, 0x6E, 0x6F, 0x77, 0x73, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x03,
    0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x04, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
    0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00
  };

  private static final long ALTER_TABLE_FRAME_CHECKSUM = 0x1F5E9C0093DB0A19L;

  /**
   * TABLE_INSERTION record object (68 covered bytes, remainder 4):
   * enabled/attached-catalog-insert.wal @50.
   */
  private static final byte[] TABLE_INSERTION_FRAME = {
    0x3C, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x1E, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
    0x00, 0x01, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x17, 0x02,
    0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x17, 0x02, 0x00, 0x00, 0x00, 0x00,
    0x00, 0x00, 0x07, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x02, 0x00, 0x00, 0x00, 0x00, 0x00,
    0x00, 0x00, 0x67, 0x31
  };

  private static final long TABLE_INSERTION_FRAME_CHECKSUM = 0xDF5245BBCC90B372L;

  @Test
  void matchesTheNativeHeaderObject() {
    assertEquals(NATIVE_HEADER_CHECKSUM, WalChecksum.compute(NATIVE_HEADER));
  }

  @Test
  void matchesEveryNativeRecordObject() {
    assertEquals(BEGIN_FRAME_CHECKSUM, WalChecksum.compute(BEGIN_FRAME));
    assertEquals(CHECKPOINT_FRAME_CHECKSUM, WalChecksum.compute(CHECKPOINT_FRAME));
    assertEquals(DROP_CATALOG_FRAME_CHECKSUM, WalChecksum.compute(DROP_CATALOG_FRAME));
    assertEquals(NODE_DELETION_FRAME_CHECKSUM, WalChecksum.compute(NODE_DELETION_FRAME));
    assertEquals(
        UPDATE_SEQUENCE_NAMED_FRAME_CHECKSUM, WalChecksum.compute(UPDATE_SEQUENCE_NAMED_FRAME));
    assertEquals(REL_DETACH_DELETE_FRAME_CHECKSUM, WalChecksum.compute(REL_DETACH_DELETE_FRAME));
    assertEquals(ALTER_TABLE_FRAME_CHECKSUM, WalChecksum.compute(ALTER_TABLE_FRAME));
    assertEquals(TABLE_INSERTION_FRAME_CHECKSUM, WalChecksum.compute(TABLE_INSERTION_FRAME));
  }

  @Test
  void streamingMatchesOneCallAcrossChunkBoundaries() {
    byte[][] objects = {
      NATIVE_HEADER,
      BEGIN_FRAME,
      NODE_DELETION_FRAME,
      CHECKPOINT_FRAME,
      UPDATE_SEQUENCE_NAMED_FRAME,
      REL_DETACH_DELETE_FRAME,
      ALTER_TABLE_FRAME,
      DROP_CATALOG_FRAME,
      TABLE_INSERTION_FRAME
    };
    for (byte[] object : objects) {
      long single = WalChecksum.compute(object);
      for (int split = 0; split <= object.length; split++) {
        WalChecksum streamed = new WalChecksum();
        streamed.update(object, 0, split);
        streamed.update(object, split, object.length - split);
        assertEquals(single, streamed.value(), "streaming diverges at split " + split);
      }
    }
  }

  @Test
  void everyByteFlipIsDetected() {
    byte[][] objects = {NATIVE_HEADER, BEGIN_FRAME, NODE_DELETION_FRAME, DROP_CATALOG_FRAME};
    for (byte[] object : objects) {
      long healthy = WalChecksum.compute(object);
      for (int i = 0; i < object.length; i++) {
        byte[] corrupted = object.clone();
        corrupted[i] ^= 0x01;
        assertNotEquals(healthy, WalChecksum.compute(corrupted), "flip at " + i + " undetected");
      }
    }
  }

  @Test
  void wordOrderMatters() {
    assertNotEquals(WalChecksum.compute(BEGIN_FRAME), WalChecksum.compute(DROP_CATALOG_FRAME));
  }
}
