package io.github.semyonsinchenko.ladybug4j.common.compat.ser;

import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.ByteOrderKind;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;

/**
 * The value layouts every reader of native and execution bytes uses: byte order {@link
 * NativeFormat#BYTE_ORDER} and single-byte alignment, because sliced vectors and native records
 * place values at offsets that are not multiples of their width. Class loading fails if the
 * contract names a byte order these layouts do not implement, so a contract edit cannot silently
 * read wrong bytes.
 *
 * <p>Lifetime: immutable constants ({@code IMMUTABLE_PLAN}).
 */
public final class NativeLayouts {

  /** {@link NativeFormat#BYTE_ORDER} as a {@link ByteOrder}. */
  public static final ByteOrder ORDER = byteOrder(NativeFormat.BYTE_ORDER);

  public static final ValueLayout.OfShort LE_SHORT =
      ValueLayout.JAVA_SHORT_UNALIGNED.withOrder(ORDER);
  public static final ValueLayout.OfInt LE_INT = ValueLayout.JAVA_INT_UNALIGNED.withOrder(ORDER);
  public static final ValueLayout.OfLong LE_LONG = ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ORDER);
  public static final ValueLayout.OfFloat LE_FLOAT =
      ValueLayout.JAVA_FLOAT_UNALIGNED.withOrder(ORDER);
  public static final ValueLayout.OfDouble LE_DOUBLE =
      ValueLayout.JAVA_DOUBLE_UNALIGNED.withOrder(ORDER);

  private NativeLayouts() {}

  static ByteOrder byteOrder(ByteOrderKind kind) {
    return switch (kind) {
      case LITTLE_ENDIAN -> ByteOrder.LITTLE_ENDIAN;
      case BIG_ENDIAN ->
          throw new IllegalStateException(
              "NativeFormat.BYTE_ORDER is " + kind + "; the native layouts are little-endian only");
    };
  }
}
