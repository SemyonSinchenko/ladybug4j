package io.github.semyonsinchenko.ladybug4j.codegen;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.zip.CRC32C;

/**
 * The on-disk form of a stage profile: what earlier processes measured per stage key, read as
 * priors by the next process. One little-endian file, written whole:
 *
 * <pre>
 * magic "LBJSTGP1" (8) | format version (4) | record count n (4, at most 4,096)
 * n records of 52 bytes: key digest (32) | interpreted nanos (8) | generated wins (4)
 *                        | interpreted wins (4) | last-use epoch day (4)
 * CRC-32C of everything above (4)
 * </pre>
 *
 * <p>A key digest is the SHA-256 of the stage key's canonical text, which holds no literal value
 * and no table or property name. A file with a wrong magic, version, count, size, duplicate digest,
 * negative field or checksum is rejected whole and never repaired.
 *
 * <p>Native counterpart: JVM-specific (no native counterpart).
 *
 * <p>Lifetime: stateless.
 */
final class StageProfile {

  /** The format's magic bytes. */
  static final byte[] MAGIC = "LBJSTGP1".getBytes(StandardCharsets.US_ASCII);

  /** The only format version read and written. */
  static final int VERSION = 1;

  /** The most records one file holds. */
  static final int MAX_RECORDS = 4_096;

  /** The bytes of one key digest. */
  static final int DIGEST_BYTES = 32;

  /** The bytes of one record. */
  static final int RECORD_BYTES = DIGEST_BYTES + 8 + 4 + 4 + 4;

  private static final int HEADER_BYTES = 8 + 4 + 4;
  private static final int CHECKSUM_BYTES = 4;

  /** The largest valid file. */
  static final int MAX_FILE_BYTES = HEADER_BYTES + MAX_RECORDS * RECORD_BYTES + CHECKSUM_BYTES;

  private StageProfile() {}

  /**
   * One stage key's record.
   *
   * @param digest the hex SHA-256 of the key's canonical text, 64 lower-case digits
   * @param interpretedNanos the key's interpreted time as of its last use, decayed per day after
   * @param generatedWins how often a morsel ended with the generated path preferred
   * @param interpretedWins how often a morsel ended with the interpreted path preferred
   * @param lastUseEpochDay the UTC day the key was last used
   */
  record Entry(
      String digest,
      long interpretedNanos,
      int generatedWins,
      int interpretedWins,
      int lastUseEpochDay) {

    Entry {
      if (digest == null || digest.length() != 2 * DIGEST_BYTES) {
        throw new IllegalArgumentException("a key digest is 64 hex digits: " + digest);
      }
      if (interpretedNanos < 0 || generatedWins < 0 || interpretedWins < 0 || lastUseEpochDay < 0) {
        throw new IllegalArgumentException("negative field in the record of " + digest);
      }
    }
  }

  /** The file holding {@code entries}, at most {@link #MAX_RECORDS} of them. */
  static byte[] encode(List<Entry> entries) {
    if (entries.size() > MAX_RECORDS) {
      throw new IllegalArgumentException(
          entries.size() + " records exceed the bound of " + MAX_RECORDS);
    }
    ByteBuffer out =
        ByteBuffer.allocate(HEADER_BYTES + entries.size() * RECORD_BYTES + CHECKSUM_BYTES)
            .order(ByteOrder.LITTLE_ENDIAN);
    out.put(MAGIC).putInt(VERSION).putInt(entries.size());
    HexFormat hex = HexFormat.of();
    for (Entry entry : entries) {
      out.put(hex.parseHex(entry.digest()))
          .putLong(entry.interpretedNanos())
          .putInt(entry.generatedWins())
          .putInt(entry.interpretedWins())
          .putInt(entry.lastUseEpochDay());
    }
    CRC32C crc = new CRC32C();
    crc.update(out.array(), 0, out.position());
    out.putInt((int) crc.getValue());
    return out.array();
  }

  /** The records of {@code bytes}, or {@code null} when the file is not a valid profile. */
  static List<Entry> decode(byte[] bytes) {
    if (bytes.length < HEADER_BYTES + CHECKSUM_BYTES || bytes.length > MAX_FILE_BYTES) {
      return null;
    }
    ByteBuffer in = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
    byte[] magic = new byte[MAGIC.length];
    in.get(magic);
    if (!Arrays.equals(magic, MAGIC) || in.getInt() != VERSION) {
      return null;
    }
    int count = in.getInt();
    if (count < 0
        || count > MAX_RECORDS
        || bytes.length != HEADER_BYTES + count * RECORD_BYTES + CHECKSUM_BYTES) {
      return null;
    }
    CRC32C crc = new CRC32C();
    crc.update(bytes, 0, bytes.length - CHECKSUM_BYTES);
    int stored =
        ByteBuffer.wrap(bytes, bytes.length - CHECKSUM_BYTES, CHECKSUM_BYTES)
            .order(ByteOrder.LITTLE_ENDIAN)
            .getInt();
    if ((int) crc.getValue() != stored) {
      return null;
    }
    HexFormat hex = HexFormat.of();
    Entry[] entries = new Entry[count];
    Set<String> digests = new HashSet<>();
    byte[] digest = new byte[DIGEST_BYTES];
    for (int i = 0; i < count; i++) {
      in.get(digest);
      long nanos = in.getLong();
      int generatedWins = in.getInt();
      int interpretedWins = in.getInt();
      int day = in.getInt();
      String text = hex.formatHex(digest);
      if (nanos < 0 || generatedWins < 0 || interpretedWins < 0 || day < 0 || !digests.add(text)) {
        return null;
      }
      entries[i] = new Entry(text, nanos, generatedWins, interpretedWins, day);
    }
    return List.of(entries);
  }
}
