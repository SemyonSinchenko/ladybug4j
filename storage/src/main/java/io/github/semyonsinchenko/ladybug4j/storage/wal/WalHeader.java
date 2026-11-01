package io.github.semyonsinchenko.ladybug4j.storage.wal;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatReader;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeUuid;

/**
 * The WAL header object of a {@code v0.22.1} WAL file ({@code WAL::writeHeader}): the 16-byte
 * {@code int128} database ID of the paired database file followed by a one-byte checksums-enabled
 * flag, 17 bytes of content. With checksums enabled an 8-byte checksum of exactly those 17 bytes
 * follows the content.
 *
 * <p>Lifetime: immutable metadata decoded from one bounded read ({@code IMMUTABLE_PLAN}).
 */
public record WalHeader(NativeUuid databaseId, boolean checksumsEnabled) {

  /** Encoded width of the header content, without the optional checksum word. */
  public static final int NATIVE_CONTENT_BYTES = 17;

  /** Encoded width of one stored checksum word. */
  public static final int CHECKSUM_WORD_BYTES = 8;

  /** Full encoded width including the stored checksum word. */
  public static int width(boolean checksumsEnabled) {
    return NATIVE_CONTENT_BYTES + (checksumsEnabled ? CHECKSUM_WORD_BYTES : 0);
  }

  /** Decodes the 17 header content bytes from {@code reader}'s bounded region. */
  public static WalHeader decode(FormatReader reader) {
    NativeUuid databaseId = reader.readUuid();
    boolean checksumsEnabled = reader.readBool();
    return new WalHeader(databaseId, checksumsEnabled);
  }

  /** The database ID in the standard 8-4-4-4-12 rendering. */
  public String databaseIdString() {
    return databaseId.toStandardString();
  }
}
