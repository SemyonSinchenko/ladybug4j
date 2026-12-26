package io.github.semyonsinchenko.ladybug4j.common.testing;

import io.github.semyonsinchenko.ladybug4j.common.memory.PublicationRetain;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Little-endian reads and writes of published bytes through a publication retain. */
public final class RetainedBytes {

  private RetainedBytes() {}

  public static byte getByte(PublicationRetain retain, long offset) {
    return read(retain, offset, 1).get(0);
  }

  public static int getInt(PublicationRetain retain, long offset) {
    return read(retain, offset, 4).getInt(0);
  }

  public static long getLong(PublicationRetain retain, long offset) {
    return read(retain, offset, 8).getLong(0);
  }

  public static void setByte(PublicationRetain retain, long offset, int value) {
    retain.writeBytes(offset, new byte[] {(byte) value});
  }

  public static void setLong(PublicationRetain retain, long offset, long value) {
    byte[] bytes = new byte[8];
    ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putLong(0, value);
    retain.writeBytes(offset, bytes);
  }

  private static ByteBuffer read(PublicationRetain retain, long offset, int length) {
    byte[] bytes = new byte[length];
    retain.readBytes(offset, bytes);
    return ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
  }
}
