package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatReader;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeUuid;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.UnsupportedFormatException;

/**
 * The page-zero database header of a {@code v0.21.1} storage-version-47 file, mirroring native
 * {@code DatabaseHeader} in its normal non-{@code DESER_DEBUG} little-endian LP64 encoding. The
 * confirmed layout occupies exactly 49 bytes: four magic bytes, a {@code uint64} storage version,
 * two {@code PageRange}s (catalog, metadata), a 16-byte {@code int128} database ID, a {@code uint8}
 * header format version, and a {@code uint32} data-file page count.
 *
 * <p>Decoding is strict and two-phase friendly: the magic must be {@code LBUG}, the storage version
 * must be exactly 47 (any other value is an {@link UnsupportedFormatException}, never a decode of a
 * different layout), the header format version must be 2, and truncation at any byte fails. The
 * zero-fill tolerance of the native WAL deserializer is deliberately not applied here. Field
 * provenance lives in {@code fixtures/native-v47/format-ledger.json}.
 *
 * <p>Lifetime: immutable metadata decoded from one bounded page ({@code IMMUTABLE_PLAN}); the
 * header holds no buffers, channels, or leases.
 */
public record DatabaseHeader(
    PageRange catalogPageRange,
    PageRange metadataPageRange,
    int dataFileNumPages,
    NativeUuid databaseId,
    long storageVersion,
    int headerFormatVersion) {

  /** The only storage version this format reader accepts. */
  public static final long STORAGE_VERSION = 47;

  /** The only header format version {@code v0.21.1} writes. */
  public static final int HEADER_FORMAT_VERSION = 2;

  /** Exact encoded size of the confirmed header fields. */
  public static final int NATIVE_BYTE_WIDTH = 49;

  /** Magic bytes of {@code StorageVersionInfo::MAGIC_BYTES}. */
  private static final byte[] MAGIC = {'L', 'B', 'U', 'G'};

  /** Decodes the strict version-47 header from {@code reader}'s bounded region. */
  public static DatabaseHeader decode(FormatReader reader) {
    for (byte expected : MAGIC) {
      if (reader.readU8() != (expected & 0xFF)) {
        throw new FormatException("file does not start with the LBUG magic bytes");
      }
    }
    long version = reader.readU64();
    if (version != STORAGE_VERSION) {
      throw new UnsupportedFormatException(
          "storage version "
              + version
              + "; this reader supports version "
              + STORAGE_VERSION
              + " only");
    }
    PageRange catalog = new PageRange(reader.readI32(), reader.readI32());
    PageRange metadata = new PageRange(reader.readI32(), reader.readI32());
    NativeUuid databaseId = reader.readUuid();
    int formatVersion = reader.readU8();
    if (formatVersion != HEADER_FORMAT_VERSION) {
      throw new UnsupportedFormatException(
          "header format version "
              + formatVersion
              + "; this reader supports version "
              + HEADER_FORMAT_VERSION
              + " only");
    }
    int dataFileNumPages = reader.readI32();
    return new DatabaseHeader(
        catalog, metadata, dataFileNumPages, databaseId, version, formatVersion);
  }

  /** Renders the header's identity as the standard database UUID string. */
  public String databaseIdString() {
    return databaseId.toStandardString();
  }
}
