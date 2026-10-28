package io.github.semyonsinchenko.ladybug4j.common.compat.ser;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * The Java-side system representation of native {@code int128_t}: a {@code uint64_t low} half and
 * an {@code int64_t high} half. The native {@code v0.21.1} byte representation is little-endian
 * {@code low} (8 bytes) followed by little-endian {@code high} (8 bytes); it is fixed here and
 * fixture-tested. This record carries raw halves; arithmetic lives with later execution stages.
 *
 * <p>Lifetime: immutable metadata ({@code IMMUTABLE_PLAN}).
 */
public record Int128(long low, long high) {

  /** Width of the native byte representation. */
  public static final int NATIVE_BYTE_WIDTH = PhysicalTypeId.INT128.width();

  /** Encodes in native order: little-endian {@code low}, then little-endian {@code high}. */
  public byte[] toNativeBytes() {
    ByteBuffer buffer = ByteBuffer.allocate(NATIVE_BYTE_WIDTH).order(ByteOrder.LITTLE_ENDIAN);
    buffer.putLong(low);
    buffer.putLong(high);
    return buffer.array();
  }

  /** Decodes {@code NATIVE_BYTE_WIDTH} native bytes starting at {@code buffer}'s position. */
  public static Int128 fromNativeBytes(ByteBuffer buffer) {
    ByteBuffer view = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN);
    return new Int128(view.getLong(), view.getLong());
  }
}
