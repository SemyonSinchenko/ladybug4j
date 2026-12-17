package io.github.semyonsinchenko.ladybug4j.storage;

import java.lang.foreign.MemorySegment;

/**
 * A compression codec contract for durable column and CSR chunks: one prepared decoder per native
 * {@code CompressionType} that turns segment pages back into values.
 *
 * <p>Native counterpart: {@code src/include/storage/compression/compression.h}. Supported codecs,
 * their identifiers, and their bit layouts are fixture-established facts of tag {@code v0.22.1};
 * unknown codes are rejected deterministically, never guessed. Pages hold an integral number of
 * values, so every decode call reads values that are fully contained in one page.
 *
 * <p>Decoders read straight from a pinned read-only page segment and write little-endian values at
 * the destination's physical width into execution or scratch memory, without an intermediate
 * per-value buffer. A value narrower than its destination extends by its stored type's signedness:
 * unsigned values zero-extend, signed values sign-extend. One-bit bodies (booleans and null
 * side-chunks) decode through {@link #decodeBits}, which copies or inverts whole words into an
 * Arrow bitmap. Constant segments occupy zero data pages, so their decoders never touch the page
 * argument.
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
   * The values of one decode block: a {@link #decode} whose first value starts a block at a page's
   * value offset that is a multiple of this and that covers whole blocks takes the codec's block
   * path for every value. A codec without blocks returns one.
   */
  default int blockValues() {
    return 1;
  }

  /**
   * Decodes {@code count} values starting at value offset {@code offsetInPage} of one pinned {@code
   * page} into {@code dst} at {@code dstByteOffset}, one {@code dstWidth}-byte little-endian value
   * per row. Implementations bound every read against the page before acting on it and fail
   * deterministically with a diagnostic naming the segment's source location on truncated or
   * impossible payloads; they never form an address past the page.
   */
  void decode(
      MemorySegment page,
      int offsetInPage,
      int count,
      MemorySegment dst,
      long dstByteOffset,
      int dstWidth);

  /**
   * {@link #decode(MemorySegment, int, int, MemorySegment, long, int)} with the caller's
   * worker-local {@code scratch} (may be null), which a codec with blocks may stage whole blocks
   * in. Values and failures are the same.
   */
  default void decode(
      MemorySegment page,
      int offsetInPage,
      int count,
      MemorySegment dst,
      long dstByteOffset,
      int dstWidth,
      UnpackScratch scratch) {
    decode(page, offsetInPage, count, dst, dstByteOffset, dstWidth);
  }

  /**
   * Decodes the single value at value offset {@code offsetInPage} of one pinned {@code page},
   * extended from its stored width like {@link #decode}, for open-time checks and sparse header
   * reads.
   */
  long decodeOne(MemorySegment page, int offsetInPage);

  /**
   * Decodes the values at the in-page value offsets held as little-endian longs in slots {@code
   * [from, from + count)} of {@code positions}, in any order, into eight-byte little-endian slots
   * of {@code dst} starting at {@code dstByteOffset}, each extended exactly like {@link
   * #decodeOne}. For scattered dictionary offsets: one call serves every position of one pinned
   * page. The largest offset of the group is bounded against the page once, before any value is
   * written; {@code dst} may be {@code positions} itself when {@code dstByteOffset} is {@code from
   * * 8}, because every slot is read before it is written.
   */
  void gather(
      MemorySegment page,
      MemorySegment positions,
      int from,
      int count,
      MemorySegment dst,
      long dstByteOffset);

  /**
   * Decodes {@code count} one-bit values starting at value offset {@code offsetInPage} into the
   * bitmap {@code dst} at bit {@code dstBit}, inverted when {@code invert} is set (native null bits
   * into Arrow validity). When inverting, returns whether any written bit is zero, that is whether
   * any row is null; without inversion it returns {@code false}. Only boolean bit-packing and
   * constant codecs have one-bit bodies.
   */
  boolean decodeBits(
      MemorySegment page,
      int offsetInPage,
      int count,
      MemorySegment dst,
      long dstBit,
      boolean invert);
}
