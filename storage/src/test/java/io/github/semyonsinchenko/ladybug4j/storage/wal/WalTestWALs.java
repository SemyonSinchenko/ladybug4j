package io.github.semyonsinchenko.ladybug4j.storage.wal;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Test-side builder that writes small WAL artifacts exactly like the pinned native writer: a
 * 17-byte header object, then record frames with a u64 length prefix, the body, and - when
 * checksums are enabled - the {@link WalChecksum} word over prefix plus body. Golden equality
 * against native fixture bytes is asserted where this builder's output must match native output.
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

  /** Appends one record frame with {@code body} = type byte plus payload fields. */
  WalTestWALs record(int typeCode, byte[] body) {
    byte[] frame = new byte[1 + body.length];
    frame[0] = (byte) typeCode;
    System.arraycopy(body, 0, frame, 1, body.length);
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

  WalTestWALs u64Record(int typeCode, long value) {
    byte[] body = new byte[8];
    putLong(body, 0, value);
    return record(typeCode, body);
  }

  WalTestWALs insertPersonStringInt64(String name, long age) {
    ByteArrayOutputStream vectors = new ByteArrayOutputStream();
    vectors.writeBytes(stringVectorBytes(name));
    vectors.writeBytes(int64VectorBytes(age));
    byte[] body = new byte[8 + 1 + 8 + 4 + vectors.size()];
    putLong(body, 0, 0); // tableID
    body[8] = WalPayloadDecoder.TABLE_TYPE_NODE;
    putLong(body, 9, 1); // numRows
    putInt(body, 17, 2); // numVectors (idx_t = uint32)
    System.arraycopy(vectors.toByteArray(), 0, body, 21, vectors.size());
    return record(WalRecordType.TABLE_INSERTION_RECORD.code(), body);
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

  static byte[] testDatabaseId() {
    // The pinned fixture database ID: 010a4c5d3694c68dab44184eef1b79ce.
    byte[] id = new byte[16];
    for (int i = 0; i < 16; i++) {
      id[i] =
          (byte)
              Integer.parseInt("010a4c5d3694c68dab44184eef1b79ce".substring(2 * i, 2 * i + 2), 16);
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
