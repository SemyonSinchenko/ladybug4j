package io.github.semyonsinchenko.ladybug4j.storage.wal;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Test-side builder that writes small WAL artifacts exactly like the pinned native writer: a
 * 17-byte header object, then record frames with a u64 length prefix, the body, the owner-catalog
 * trailer (the main catalog's eight zero bytes unless a test says otherwise), and - when checksums
 * are enabled - the {@link WalChecksum} word over prefix plus payload. Golden equality against
 * native fixture bytes is asserted where this builder's output must match native output.
 */
final class WalTestWALs {

  static final byte CHECKSUMS_ENABLED = 1;
  static final byte CHECKSUMS_DISABLED = 0;

  private final ByteArrayOutputStream out = new ByteArrayOutputStream();
  private final boolean checksummed;

  private WalTestWALs(byte[] databaseId, boolean checksummed) {
    this.checksummed = checksummed;
    out.writeBytes(databaseId);
    out.write(checksummed ? CHECKSUMS_ENABLED : CHECKSUMS_DISABLED);
    if (checksummed) {
      byte[] content = out.toByteArray();
      writeLong(out, WalChecksum.compute(content));
    }
  }

  static WalTestWALs enabled(byte[] databaseId) {
    return new WalTestWALs(databaseId, true);
  }

  static WalTestWALs disabled(byte[] databaseId) {
    return new WalTestWALs(databaseId, false);
  }

  /** Appends one record frame: the type byte, {@code body}, and the main catalog's trailer. */
  WalTestWALs record(int typeCode, byte[] body) {
    return rawRecord(typeCode, concat(body, ownerTrailer("")));
  }

  /** Appends one record frame owned by {@code ownerCatalogName}. */
  WalTestWALs recordOwnedBy(int typeCode, byte[] body, String ownerCatalogName) {
    return rawRecord(typeCode, concat(body, ownerTrailer(ownerCatalogName)));
  }

  /** Appends one record frame whose payload is the type byte plus exactly {@code afterType}. */
  WalTestWALs rawRecord(int typeCode, byte[] afterType) {
    byte[] frame = new byte[1 + afterType.length];
    frame[0] = (byte) typeCode;
    System.arraycopy(afterType, 0, frame, 1, afterType.length);
    writeLong(out, frame.length);
    out.writeBytes(frame);
    if (checksummed) {
      byte[] prefix = out.toByteArray();
      byte[] covered = new byte[8 + frame.length];
      System.arraycopy(prefix, prefix.length - 8 - frame.length, covered, 0, covered.length);
      writeLong(out, WalChecksum.compute(covered));
    }
    return this;
  }

  WalTestWALs emptyRecord(int typeCode) {
    return record(typeCode, new byte[0]);
  }

  /** A checkpoint marker declaring {@code bundleFormatVersion}. */
  WalTestWALs checkpoint(long bundleFormatVersion) {
    return u64Record(WalRecordType.CHECKPOINT_RECORD.code(), bundleFormatVersion);
  }

  /** The serialized owner-catalog trailer: u64 byte length plus the UTF-8 name. */
  static byte[] ownerTrailer(String ownerCatalogName) {
    byte[] name = ownerCatalogName.getBytes(StandardCharsets.UTF_8);
    byte[] trailer = new byte[8 + name.length];
    putLong(trailer, 0, name.length);
    System.arraycopy(name, 0, trailer, 8, name.length);
    return trailer;
  }

  static byte[] concat(byte[] first, byte[] second) {
    byte[] out = new byte[first.length + second.length];
    System.arraycopy(first, 0, out, 0, first.length);
    System.arraycopy(second, 0, out, first.length, second.length);
    return out;
  }

  WalTestWALs u64Record(int typeCode, long value) {
    byte[] body = new byte[8];
    putLong(body, 0, value);
    return record(typeCode, body);
  }

  WalTestWALs insertPersonStringInt64(String name, long age) {
    return record(WalRecordType.TABLE_INSERTION_RECORD.code(), insertionBody(name, age));
  }

  /** The TABLE_INSERTION body (after the type byte, before the trailer) of one Person row. */
  static byte[] insertionBody(String name, long age) {
    ByteArrayOutputStream vectors = new ByteArrayOutputStream();
    vectors.writeBytes(stringVectorBytes(name));
    vectors.writeBytes(int64VectorBytes(age));
    byte[] body = new byte[8 + 1 + 8 + 4 + vectors.size()];
    putLong(body, 0, 0); // tableID
    body[8] = WalPayloadDecoder.TABLE_TYPE_NODE;
    putLong(body, 9, 1); // numRows
    putInt(body, 17, 2); // numVectors (idx_t = uint32)
    System.arraycopy(vectors.toByteArray(), 0, body, 21, vectors.size());
    return body;
  }

  static byte[] stringVectorBytes(String value) {
    byte[] text = value.getBytes(StandardCharsets.UTF_8);
    ByteArrayOutputStream vector = new ByteArrayOutputStream();
    vector.writeBytes(new byte[] {0x32, 0x14, 0x00}); // STRING(STRING, INTERNAL)
    writeLong(vector, 1); // numValues
    vector.write(0); // not null
    vector.writeBytes(new byte[] {0x32, 0x14, 0x00}); // repeated value type
    vector.write(0); // not null
    writeInt(vector, 0); // childrenSize (native uint32_t)
    writeLong(vector, text.length);
    vector.writeBytes(text);
    return vector.toByteArray();
  }

  static byte[] int64VectorBytes(long value) {
    ByteArrayOutputStream vector = new ByteArrayOutputStream();
    vector.writeBytes(new byte[] {0x17, 0x02, 0x00}); // INT64(INT64, INTERNAL)
    writeLong(vector, 1); // numValues
    vector.write(0); // not null
    vector.writeBytes(new byte[] {0x17, 0x02, 0x00});
    vector.write(0);
    writeInt(vector, 0); // childrenSize (native uint32_t)
    writeLong(vector, value);
    return vector.toByteArray();
  }

  static void writeInt(ByteArrayOutputStream out, int value) {
    byte[] raw = new byte[4];
    putInt(raw, 0, value);
    out.writeBytes(raw);
  }

  byte[] bytes() {
    return out.toByteArray();
  }

  /** The raw stored database ID bytes of the regenerated native-v49 WAL fixtures. */
  static final String TEST_DATABASE_ID_HEX = "9f93153ea051f99e56479bb210d96111";

  static byte[] testDatabaseId() {
    byte[] id = new byte[16];
    for (int i = 0; i < 16; i++) {
      id[i] = (byte) Integer.parseInt(TEST_DATABASE_ID_HEX.substring(2 * i, 2 * i + 2), 16);
    }
    return id;
  }

  static void writeLong(ByteArrayOutputStream out, long value) {
    byte[] raw = new byte[8];
    putLong(raw, 0, value);
    out.writeBytes(raw);
  }

  static void putLong(byte[] dest, int offset, long value) {
    for (int i = 0; i < 8; i++) {
      dest[offset + i] = (byte) (value >>> (8 * i));
    }
  }

  static void putInt(byte[] dest, int offset, int value) {
    for (int i = 0; i < 4; i++) {
      dest[offset + i] = (byte) (value >>> (8 * i));
    }
  }
}
