package io.github.semyonsinchenko.ladybug4j.common.compat;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Internal graph entity identifier, mirroring native {@code internalID_t}.
 *
 * <p>The logical presentation is {@code (tableId, offset)}. The native {@code v0.21.1}
 * representation is an AoS struct of two little-endian {@code uint64} fields in the order {@code
 * (offset, tableId)}; this encoding is fixed here and fixture-tested. Execution stages later
 * represent identifiers as named struct-of-arrays buffers, never by reusing this byte layout ad
 * hoc.
 *
 * <p>Lifetime: the identifier value is immutable metadata wherever it is retained ({@code
 * IMMUTABLE_PLAN}); execution buffers later hold its components separately.
 */
public record InternalId(long tableId, long offset) {

  /** Native {@code INVALID_TABLE_ID} ({@code UINT64_MAX}). */
  public static final long INVALID_TABLE_ID = -1L;

  /** Native {@code INVALID_OFFSET} ({@code UINT64_MAX}). */
  public static final long INVALID_OFFSET = -1L;

  /** Width of the native AoS byte representation. */
  public static final int NATIVE_BYTE_WIDTH = PhysicalTypeId.INTERNAL_ID.width();

  public static InternalId invalid() {
    return new InternalId(INVALID_TABLE_ID, INVALID_OFFSET);
  }

  /**
   * Encodes the identifier in native AoS byte order: little-endian {@code offset}, then {@code
   * tableId}.
   */
  public byte[] toNativeAos() {
    ByteBuffer buffer = ByteBuffer.allocate(NATIVE_BYTE_WIDTH).order(ByteOrder.LITTLE_ENDIAN);
    buffer.putLong(offset);
    buffer.putLong(tableId);
    return buffer.array();
  }

  /** Decodes {@code NATIVE_BYTE_WIDTH} native AoS bytes starting at {@code buffer}'s position. */
  public static InternalId fromNativeAos(ByteBuffer buffer) {
    ByteBuffer view = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN);
    long offset = view.getLong();
    long tableId = view.getLong();
    return new InternalId(tableId, offset);
  }

  /** Decodes a native AoS byte array of exactly {@link #NATIVE_BYTE_WIDTH} bytes. */
  public static InternalId fromNativeAos(byte[] bytes) {
    if (bytes.length != NATIVE_BYTE_WIDTH) {
      throw new IllegalArgumentException(
          "native internal ID is " + NATIVE_BYTE_WIDTH + " bytes, got " + bytes.length);
    }
    return fromNativeAos(ByteBuffer.wrap(bytes));
  }
}
