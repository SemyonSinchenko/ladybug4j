package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatReader;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeUuid;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.UnsupportedFormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.storage.model.PageRange;

/**
 * The page-zero database header of a {@code v0.22.1} storage-version-49 file, mirroring native
 * {@code DatabaseHeader} in its normal non-{@code DESER_DEBUG} little-endian LP64 encoding. The
 * confirmed layout occupies exactly 49 bytes: four magic bytes, a {@code uint64} storage version,
 * two {@code PageRange}s (catalog, metadata), a 16-byte {@code int128} database ID, a {@code uint8}
 * header format version, and a {@code uint32} data-file page count.
 *
 * <p>Decoding is strict and two-phase friendly: the magic must be {@code LBUG}, the storage version
 * must be exactly 47 (any other value is an {@link UnsupportedFormatException}, never a decode of a
 * different layout), the header format version must be 2, and truncation at any byte fails. The
 * zero-fill tolerance of the native WAL deserializer is deliberately not applied here. Field
 * provenance lives in {@code fixtures/native-v49/format-ledger.json}.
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

  /** Exact encoded size of the confirmed header fields. */
  public static final int NATIVE_BYTE_WIDTH = 49;

  /** Decodes the strict version-49 header from {@code reader}'s bounded region. */
  public static DatabaseHeader decode(FormatReader reader) {
    for (int i = 0; i < NativeFormat.MAGIC.length(); i++) {
      if (reader.readU8() != NativeFormat.MAGIC.charAt(i)) {
        throw new FormatException(
            "file does not start with the " + NativeFormat.MAGIC + " magic bytes");
      }
    }
    long version = reader.readU64();
    if (version != NativeFormat.STORAGE_VERSION) {
      throw new UnsupportedFormatException(
          "storage version "
              + version
              + "; this reader supports version "
              + NativeFormat.STORAGE_VERSION
              + " only");
    }
    PageRange catalog = new PageRange(reader.readI32(), reader.readI32());
    PageRange metadata = new PageRange(reader.readI32(), reader.readI32());
    NativeUuid databaseId = reader.readUuid();
    int formatVersion = reader.readU8();
    if (formatVersion != NativeFormat.HEADER_FORMAT_VERSION) {
      throw new UnsupportedFormatException(
          "header format version "
              + formatVersion
              + "; this reader supports version "
              + NativeFormat.HEADER_FORMAT_VERSION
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
