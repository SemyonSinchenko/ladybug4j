package io.github.semyonsinchenko.ladybug4j.common.compat.ser;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import java.nio.ByteBuffer;

/**
 * The Java-side value of native {@code common::uuid}: an {@code int128_t} rendered by flipping the
 * most significant bit and printing the halves as the standard 8-4-4-4-12 hexadecimal form. The
 * stored form and the rendering are pinned to {@code v0.21.1} {@code UUID::toString} and {@code
 * UUID::fromString}; database headers store the raw {@code int128_t} bytes.
 *
 * <p>Lifetime: immutable metadata ({@code IMMUTABLE_PLAN}).
 */
public record NativeUuid(Int128 value) {

  /** Width of the native byte representation (the carried int128). */
  public static final int NATIVE_BYTE_WIDTH = LogicalTypeId.UUID.physicalType().width();

  /** Renders in the native 8-4-4-4-12 form, undoing the order-preserving sign-bit flip. */
  public String toStandardString() {
    long high = value.high() ^ Long.MIN_VALUE;
    long low = value.low();
    return String.format(
        "%08x-%04x-%04x-%04x-%012x",
        high >>> 32, (high >>> 16) & 0xFFFFL, high & 0xFFFFL, low >>> 48, low & 0xFFFFFFFFFFFFL);
  }

  /** Encodes the carried int128 in native byte order. */
  public byte[] toNativeBytes() {
    return value.toNativeBytes();
  }

  /** Decodes {@code NATIVE_BYTE_WIDTH} native bytes starting at {@code buffer}'s position. */
  public static NativeUuid fromNativeBytes(ByteBuffer buffer) {
    return new NativeUuid(Int128.fromNativeBytes(buffer));
  }

  @Override
  public String toString() {
    return toStandardString();
  }
}
