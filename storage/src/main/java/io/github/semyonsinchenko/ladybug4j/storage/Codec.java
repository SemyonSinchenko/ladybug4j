package io.github.semyonsinchenko.ladybug4j.storage;

/**
 * A compression codec contract for durable column and CSR chunks: one prepared decoder per native
 * {@code CompressionType} that turns segment pages back into values.
 *
 * <p>Native counterpart: {@code src/include/storage/compression/compression.h}. Supported codecs,
 * their identifiers, and their bit layouts are fixture-established facts of tag {@code v0.21.1};
 * unknown codes are rejected deterministically, never guessed. Pages hold an integral number of
 * values, so every decode call reads values that are fully contained in one page.
 *
 * <p>Decoded values land in a reusable {@code long[]} destination in value order: 64-bit slots
 * carry signed 64-bit, 32-bit, and boolean (0/1) payloads without boxing. Null handling is not a
 * codec concern; null side-chunks decode through the boolean-bit-packing or constant codec and
 * invert into Arrow-polarity validity in the column scanner. Constant segments occupy zero data
 * pages, so their decoders never touch the page argument.
 *
 * <p>Lifetime: one codec instance per segment ({@code IMMUTABLE_PLAN} metadata bound); decoders
 * retain no pages, leases, or decoded bytes, so instances are reusable across scans.
 */
public interface Codec {

  /**
   * Rejects a compression code outside the required fixture-established set with the segment's
   * source location, for eager open-time validation.
   */
  static void requireKnown(int compressionCode, String sourceLocation) {
    Codecs.requireKnown(compressionCode, sourceLocation);
  }

  /** Resolves and validates the codec of one segment before any page is read. */
  static Codec open(
      int compressionCode,
      int valueWidth,
      boolean signed,
      StorageMetadata.ColumnChunkMetadata metadata,
      String sourceLocation) {
    return Codecs.open(compressionCode, valueWidth, signed, metadata, sourceLocation);
  }

  /** The native {@code CompressionType} code this codec decodes. */
  int code();

  /**
   * The number of values one {@code pageSize}-byte page fully holds; the last page of a segment may
   * hold fewer. Constant segments occupy zero pages, so the value is {@link Long#MAX_VALUE} exactly
   * like the native {@code CompressionMetadata::numValues}.
   */
  long numValuesPerPage(int pageSize);

  /**
   * Decodes {@code numValues} values starting at value offset {@code offsetInPage} of one
   * already-read {@code page} into {@code dst[dstOffset..]}. Implementations bound every read
   * against the page before acting on it and fail deterministically with a diagnostic naming the
   * segment's source location on truncated or impossible payloads.
   */
  void decodePage(byte[] page, int offsetInPage, int numValues, long[] dst, int dstOffset);
}
