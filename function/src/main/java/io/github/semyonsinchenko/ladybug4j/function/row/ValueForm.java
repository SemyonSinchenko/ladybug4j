package io.github.semyonsinchenko.ladybug4j.function.row;

import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;

/**
 * The value forms a materialized row column can hold: fixed widths of one, two, four, eight and
 * sixteen bytes, Boolean, UTF-8 with offsets, and internal ID. It replaces the per-module
 * vocabularies (a row-buffer kind plus an {@code int} width, an aggregate value kind, and an
 * order-key kind) with one closed set every row-format dispatch switches over.
 *
 * <p>Nested forms are deliberately absent; a later change adds them here and the compiler lists
 * every switch that must handle them.
 *
 * <p>Lifetime: immutable metadata ({@code IMMUTABLE_PLAN}); no state, no buffers.
 */
public enum ValueForm {
  FIXED_1(1),
  FIXED_2(2),
  FIXED_4(4),
  FIXED_8(8),
  FIXED_16(16),
  BOOLEAN(1),
  UTF8(0),
  INTERNAL_ID(8);

  private final int byteWidth;

  ValueForm(int byteWidth) {
    this.byteWidth = byteWidth;
  }

  /**
   * The storage width in bytes: the fixed width itself, one byte for a Boolean result column or one
   * bit in a packed buffer, eight for each of an internal ID's two arrays, and zero for UTF-8,
   * whose bytes are separate. This is the value {@code RowBuffer.width} returns.
   */
  public int byteWidth() {
    return byteWidth;
  }

  /**
   * The storage form of {@code layout}.
   *
   * @throws IllegalArgumentException for a fixed width other than 1, 2, 4, 8 or 16, and for a
   *     layout with no materialized form
   */
  public static ValueForm of(VectorLayout layout) {
    return switch (layout.form()) {
      case FIXED_WIDTH -> fixed(layout.byteWidth());
      case BOOLEAN -> BOOLEAN;
      case UTF8 -> UTF8;
      case INTERNAL_ID -> INTERNAL_ID;
      case UNSUPPORTED ->
          throw new IllegalArgumentException(
              "no materialized layout for " + layout.unsupportedKind());
    };
  }

  /** The fixed form of a byte width, the only switch over a row-storage width. */
  private static ValueForm fixed(int byteWidth) {
    return switch (byteWidth) {
      case 1 -> FIXED_1;
      case 2 -> FIXED_2;
      case 4 -> FIXED_4;
      case 8 -> FIXED_8;
      case 16 -> FIXED_16;
      default -> throw new IllegalArgumentException("unsupported fixed width " + byteWidth);
    };
  }
}
