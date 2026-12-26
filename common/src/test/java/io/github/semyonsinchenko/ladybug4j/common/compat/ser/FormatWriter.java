package io.github.semyonsinchenko.ladybug4j.common.compat.ser;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * The encoding counterpart of {@link FormatReader}, pinned to the same {@code v0.22.1} byte layout.
 * It is implementation support for round-trip verification against golden fixture bytes: the
 * initial roadmap never writes native files, so this class stays package-private and grows only
 * with fixtures that establish an encoding.
 *
 * <p>Lifetime: one in-memory buffer per instance ({@code BATCH_LOCAL}).
 */
final class FormatWriter {

  private final ByteArrayOutputStream out = new ByteArrayOutputStream();

  byte[] toBytes() {
    return out.toByteArray();
  }

  FormatWriter writeU8(int value) {
    if (value < 0 || value > 0xFF) {
      throw new IllegalArgumentException("u8 out of range: " + value);
    }
    out.write(value);
    return this;
  }

  FormatWriter writeBool(boolean value) {
    return writeU8(value ? 1 : 0);
  }

  FormatWriter writeI16(int value) {
    out.write(value & 0xFF);
    out.write((value >>> 8) & 0xFF);
    return this;
  }

  FormatWriter writeI32(int value) {
    out.write(value & 0xFF);
    out.write((value >>> 8) & 0xFF);
    out.write((value >>> 16) & 0xFF);
    out.write((value >>> 24) & 0xFF);
    return this;
  }

  FormatWriter writeI64(long value) {
    for (int i = 0; i < 8; i++) {
      out.write((int) ((value >>> (8 * i)) & 0xFF));
    }
    return this;
  }

  FormatWriter writeF32Bits(float value) {
    return writeI32(Float.floatToRawIntBits(value));
  }

  FormatWriter writeF64Bits(double value) {
    return writeI64(Double.doubleToRawLongBits(value));
  }

  FormatWriter writeInt128(Int128 value) {
    byte[] bytes = value.toNativeBytes();
    out.write(bytes, 0, bytes.length);
    return this;
  }

  FormatWriter writeString(String value) {
    byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
    writeI64(bytes.length);
    out.write(bytes, 0, bytes.length);
    return this;
  }

  FormatWriter writeVectorCount(long count) {
    return writeI64(count);
  }

  /** Writes the native optional {@code isNull} flag: one for absent, zero for present. */
  FormatWriter writeOptionalPresent(boolean present) {
    return writeBool(!present);
  }
}
